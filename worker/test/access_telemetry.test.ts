import { describe, expect, it } from "vitest";
import {
  type ActionSpec,
  MAX_CLOCK_SKEW_MS,
  ProtocolError,
  accessError,
  normalizeAccess,
  normalizeLevel,
  parseTelemetry,
  summarizeTelemetry,
  TelemetryAggregator,
  validateManifest,
} from "../src/protocol";

const base = {
  vendor: "x",
  model: "y",
  kind: "power_supply",
  actions: [{ name: "emergency_stop", description: "", input_schema: { type: "object" }, mutating: true }],
};

describe("manifest extensions", () => {
  it("keeps access, confirm, ui, traits and telemetry channels", () => {
    const m = validateManifest({
      ...base,
      traits: ["power_output/1", "telemetry/1", "bad trait", "power_output/1"],
      telemetry: [{ name: "out1.v", unit: "V", label: "Output 1 voltage" }, { name: "bad name!" }, { unit: "A" }],
      actions: [
        ...base.actions,
        { name: "set_limits", description: "", input_schema: { type: "object" }, mutating: true, access: "explicit", confirm: true, ui: { group: "Limits", widget: "slider", unit: "V", junk: 1 } },
        { name: "reset_protection", description: "", mutating: true, access: "dashboard" },
        { name: "calibrate", description: "", mutating: true, access: "none" },
        { name: "get_status", description: "", access: "normal" },
      ],
    });
    expect(m.traits).toEqual(["power_output/1", "telemetry/1"]);
    expect(m.telemetry).toEqual([{ name: "out1.v", unit: "V", label: "Output 1 voltage" }]);
    const by = Object.fromEntries(m.actions.map((a) => [a.name, a]));
    expect(by.set_limits.access).toBe("explicit");
    expect(by.set_limits.confirm).toBe(true);
    expect(by.set_limits.ui).toEqual({ group: "Limits", widget: "slider", unit: "V" });
    expect(by.reset_protection.access).toBe("dashboard");
    expect(by.calibrate.access).toBe("none");
    expect(by.get_status.access).toBeUndefined(); // normal is the default and not stored
  });

  it("never protects emergency_stop", () => {
    const m = validateManifest({ ...base, actions: [{ name: "emergency_stop", mutating: true, access: "none" }] });
    expect(m.actions[0].access).toBeUndefined();
  });

  it("maps unknown access levels to dashboard and the old 'any' to normal", () => {
    expect(normalizeAccess(undefined)).toBe("normal");
    expect(normalizeAccess("any")).toBe("normal");
    expect(normalizeAccess("explicit")).toBe("explicit");
    expect(normalizeAccess("two_person_rule")).toBe("dashboard");
    expect(normalizeAccess(3)).toBe("dashboard");
  });
});

describe("access check", () => {
  const spec = (access?: ActionSpec["access"]): ActionSpec => ({ name: "a", description: "", input_schema: {}, mutating: true, access });
  it("normal: everyone", () => {
    expect(accessError(spec(), "mcp", false)).toBeNull();
    expect(accessError(spec("normal"), "dashboard", false)).toBeNull();
  });
  it("explicit: needs the confirmation from both sides", () => {
    expect(accessError(spec("explicit"), "mcp", false)).toMatch(/confirm: true/);
    expect(accessError(spec("explicit"), "mcp", true)).toBeNull();
    // a person in the dashboard has everything the device offers (DEVICE_MODEL.md section 4)
    expect(accessError(spec("explicit"), "dashboard", false)).toBeNull();
    expect(accessError(spec("explicit"), "dashboard", true)).toBeNull();
  });
  it("dashboard: people only, even with confirm", () => {
    expect(accessError(spec("dashboard"), "mcp", true)).toMatch(/dashboard/);
    expect(accessError(spec("dashboard"), "dashboard", false)).toBeNull();
  });
  it("none: nobody", () => {
    expect(accessError(spec("none"), "mcp", true)).toMatch(/access: none/);
    expect(accessError(spec("none"), "dashboard", true)).toMatch(/access: none/);
  });
});

describe("event levels", () => {
  it("defaults to info", () => {
    expect(normalizeLevel("alarm")).toBe("alarm");
    expect(normalizeLevel("warning")).toBe("warning");
    expect(normalizeLevel("panic")).toBe("info");
    expect(normalizeLevel(undefined)).toBe("info");
  });
});

describe("telemetry parsing", () => {
  const now = 1_765_000_000_000;
  it("single sample without t gets the receive time", () => {
    expect(parseTelemetry({ values: { "out1.v": 12.5, on: true, x: null } }, now)).toEqual([{ t: now, v: { "out1.v": 12.5, on: 1, x: null } }]);
  });
  it("batches are sorted and keep device time when the clock is right", () => {
    const s = parseTelemetry({ samples: [{ t: now / 1000 - 1, values: { a: 2 } }, { t: now / 1000 - 2, values: { a: 1 } }] }, now);
    expect(s.map((x) => x.t)).toEqual([now - 2000, now - 1000]);
  });
  it("corrects a wrong device clock, keeping the spacing", () => {
    const s = parseTelemetry({ samples: [{ t: 1, values: { a: 1 } }, { t: 2, values: { a: 2 } }] }, now);
    expect(s.map((x) => x.t)).toEqual([now - 1000, now]);
    const ok = parseTelemetry({ t: now / 1000 - MAX_CLOCK_SKEW_MS / 2000, values: { a: 1 } }, now);
    expect(ok[0].t).toBe(now - MAX_CLOCK_SKEW_MS / 2);
  });
  it("rejects bad input", () => {
    const bad = [{ values: "x" }, { values: { "bad name": 1 } }, { values: { a: "1" } }, { values: { a: Infinity } }, { samples: [{ values: { a: 1 } }] }, { samples: new Array(601).fill({ t: 1, values: {} }) }];
    for (const m of bad) expect(() => parseTelemetry(m as Record<string, unknown>, now), JSON.stringify(m).slice(0, 60)).toThrow(ProtocolError);
    const many = Object.fromEntries(Array.from({ length: 33 }, (_, i) => [`c${i}`, i]));
    expect(() => parseTelemetry({ values: many }, now)).toThrow(/32/);
  });
});

describe("telemetry summary", () => {
  const from = 1_765_000_000_000;
  const samples = Array.from({ length: 100 }, (_, i) => ({ t: from + i * 1000, v: { v: i, i: i % 2 ? null : 1 } }));
  it("returns the samples when they fit", () => {
    const r = summarizeTelemetry(samples, { fromMs: from + 10_000, toMs: from + 14_000, maxPoints: 10, units: { v: "V" } });
    const v = r.channels.v as { t_s: number[]; v: number[]; unit: string; n: number };
    expect(v).toEqual({ unit: "V", n: 5, t_s: [0, 1, 2, 3, 4], v: [10, 11, 12, 13, 14] });
    expect(r.latest).toEqual({ t: new Date(from + 99_000).toISOString(), values: { v: 99, i: null } });
  });
  it("buckets min/max/mean when there are more points", () => {
    const r = summarizeTelemetry(samples, { fromMs: from, toMs: from + 100_000, maxPoints: 10, channels: ["v"] });
    expect(Object.keys(r.channels)).toEqual(["v"]);
    const v = r.channels.v as { bucket_s: number; v_min: number[]; v_max: number[]; v_mean: number[]; n: number };
    expect(v.n).toBe(100);
    expect(v.bucket_s).toBe(10);
    expect(v.v_min[0]).toBe(0);
    expect(v.v_max[0]).toBe(9);
    expect(v.v_mean[0]).toBe(4.5);
    expect(v.v_max[9]).toBe(99);
  });
  it("ignores nulls in buckets", () => {
    const r = summarizeTelemetry(samples, { fromMs: from, toMs: from + 100_000, maxPoints: 5, channels: ["i"] });
    const i = r.channels.i as { v_mean: number[]; n: number };
    expect(i.v_mean).toEqual([1, 1, 1, 1, 1]);
  });
});

describe("telemetry aggregator (bounded memory)", () => {
  const from = 1_765_000_000_000;
  it("switches a channel to buckets once it passes maxPoints, with the same result", () => {
    const n = 100_000; // e.g. 10 Hz for almost 3 h
    const agg = new TelemetryAggregator(from, from + n * 100, 50);
    for (let i = 0; i < n; i++) agg.add({ t: from + i * 100, v: { v: Math.sin(i / 1000), on: 1 } });
    const r = agg.result({ v: "V" });
    const v = r.v as { n: number; unit: string; v_min: number[]; v_max: number[]; bucket_s: number };
    expect(v.n).toBe(n);
    expect(v.unit).toBe("V");
    expect(v.v_min).toHaveLength(50);
    expect(v.bucket_s).toBe(200);
    expect(Math.max(...v.v_max)).toBeCloseTo(1, 3);
    expect(Math.min(...v.v_min)).toBeCloseTo(-1, 3);
    // internal state holds no raw samples any more
    expect((agg as unknown as { chans: Map<string, { raw: unknown }> }).chans.get("v")!.raw).toBeNull();
  });
  it("keeps raw samples sorted, filters range and channels", () => {
    const agg = new TelemetryAggregator(from, from + 10_000, 10, ["a"]);
    agg.add({ t: from + 3000, v: { a: 3, b: 9 } });
    agg.add({ t: from + 1000, v: { a: 1 } });
    agg.add({ t: from + 20_000, v: { a: 99 } }); // outside the range
    const r = agg.result();
    expect(Object.keys(r)).toEqual(["a"]);
    expect(r.a).toEqual({ n: 2, t_s: [1, 3], v: [1, 3] });
  });
});
