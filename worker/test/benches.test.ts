// Bench layouts: what the server accepts (src/benches.ts), and which panels the bench offers.
import { describe, expect, it } from "vitest";
import { cleanName, parseLayout, validateLayout } from "../src/benches";
import { PANELS_JS } from "../src/panels";

const tile = (over: Record<string, unknown> = {}) => ({ id: "t1", device: "psu1", type: "power_output", key: "power_output", x: 1, y: 1, w: 4, h: 10, ...over });

describe("validateLayout", () => {
  it("accepts a normal layout and drops unknown fields", () => {
    const v = validateLayout({ tiles: [tile({ extra: 1 }), tile({ id: "t2", device: "cam", type: "picture", key: "capture:front", x: 5, w: 8 })], other: true });
    expect(v).toEqual({ tiles: [tile(), tile({ id: "t2", device: "cam", type: "picture", key: "capture:front", x: 5, w: 8 })], frames: [] });
  });

  it("refuses what does not fit or is not a tile", () => {
    const bad: [unknown, string][] = [
      [null, "object"],
      [{ tiles: {} }, "list"],
      [{ tiles: [tile({ x: 10, w: 4 })] }, "12 columns"],
      [{ tiles: [tile({ x: 0 })] }, "12 columns"],
      [{ tiles: [tile({ w: 1.5 })] }, "12 columns"],
      [{ tiles: [tile({ h: 0 })] }, "y or h"],
      [{ tiles: [tile({ y: 100000 })] }, "y or h"],
      [{ tiles: [tile({ h: 81 })] }, "y or h"],
      [{ tiles: [tile({ device: "Bad Id" })] }, "device"],
      [{ tiles: [tile({ type: "<script>" })] }, "panel type"],
      [{ tiles: [tile({ key: "a\nb" })] }, "panel key"],
      [{ tiles: [tile({ id: "x y" })] }, "invalid id"],
      [{ tiles: [tile(), tile()] }, "duplicate"],
      [{ tiles: Array.from({ length: 65 }, (_, i) => tile({ id: "t" + i })) }, "at most"],
    ];
    for (const [raw, msg] of bad) expect(validateLayout(raw)).toContain(msg);
  });

  it("accepts every tile stacked at full height (whatever the page's layout rules produce)", () => {
    const tiles = Array.from({ length: 64 }, (_, i) => tile({ id: "t" + i, x: 1, w: 12, y: 1 + i * 80, h: 80 }));
    expect(validateLayout({ tiles })).toEqual({ tiles, frames: [] });
  });

  it("keeps simple per-tile options and refuses anything else", () => {
    expect(validateLayout({ tiles: [tile({ opts: { style: "knob", n: 2, b: true } })] })).toEqual({ tiles: [tile({ opts: { style: "knob", n: 2, b: true } })], frames: [] });
    expect(validateLayout({ tiles: [tile({ opts: {} })] })).toEqual({ tiles: [tile()], frames: [] });
    for (const opts of [[], { style: { x: 1 } }, { Bad: 1 }, { s: "x".repeat(41) }, { s: "a\nb" }, Object.fromEntries(Array.from({ length: 9 }, (_, i) => ["k" + i, 1]))])
      expect(validateLayout({ tiles: [tile({ opts })] })).toMatch(/tile 0: /);
  });

  it("frames: labelled rectangles within the grid", () => {
    const f = { id: "f1", label: "Power supply", x: 1, y: 1, w: 6, h: 10 };
    expect(validateLayout({ tiles: [], frames: [f] })).toEqual({ tiles: [], frames: [f] });
    expect(validateLayout({ tiles: [] })).toEqual({ tiles: [], frames: [] });
    expect(validateLayout({ tiles: [], frames: [{ ...f, x: 8 }] })).toContain("12 columns");
    expect(validateLayout({ tiles: [], frames: [f, f] })).toContain("duplicate");
    expect(validateLayout({ tiles: [], frames: [{ ...f, label: "x".repeat(61) }] })).toContain("label");
    expect(validateLayout({ tiles: [], frames: {} })).toContain("list");
  });

  it("parseLayout falls back to an empty bench for broken stored JSON", () => {
    expect(parseLayout("not json")).toEqual({ tiles: [], frames: [] });
    expect(parseLayout(JSON.stringify({ tiles: [tile({ w: 99 })] }))).toEqual({ tiles: [], frames: [] });
  });

  it("cleanName trims, keeps one line and refuses empty names", () => {
    expect(cleanName("  Coffee\n machine  ")).toBe("Coffee machine");
    expect(cleanName("   ")).toBeNull();
    expect(cleanName(42)).toBeNull();
    expect(cleanName("x".repeat(200))?.length).toBe(80);
  });
});

describe("panels on the bench and on the device page", () => {
  const BLP = new Function(`${PANELS_JS}; return BLP;`)() as { panelsFor(dev: unknown, where?: string): { type: string; key: string }[] };
  const scope = { traits: [], telemetry: [], actions: [{ name: "screenshot" }, { name: "run", mutating: true }, { name: "calibrate", access: "none" }, { name: "emergency_stop" }] };
  const camera = {
    traits: ["camera/1"],
    telemetry: [],
    actions: [{ name: "capture", input_schema: { properties: { camera: { enum: ["front", "desk"] } } } }, { name: "get_info" }],
  };

  it("the bench offers picture, live values and single actions; the device page does not", () => {
    expect(BLP.panelsFor(scope, "bench").map((p) => p.type + ":" + p.key)).toEqual(["picture:screenshot", "action:run"]);
    expect(BLP.panelsFor(scope, "device")).toEqual([]);
    expect(BLP.panelsFor({ ...scope, telemetry: [{ name: "x" }] }, "bench").map((p) => p.type)).toContain("readouts");
  });

  it("a power supply offers the whole panel and its parts: switch, each setpoint as slider and as knob, each value", () => {
    const psu = {
      traits: ["power_output/1"],
      telemetry: [{ name: "out1.v", unit: "V" }, { name: "out1.on" }],
      actions: [{ name: "get_status" }, { name: "set_output", mutating: true, input_schema: { properties: { voltage_v: {}, current_a: {} } } }],
    };
    const got = BLP.panelsFor(psu, "bench").map((p) => p.type + ":" + p.key + ((p as { opts?: { style?: string } }).opts?.style ? ":" + (p as { opts?: { style?: string } }).opts?.style : ""));
    expect(got).toEqual(expect.arrayContaining(["power_output:power_output", "power_switch:out1", "power_setpoint:out1:voltage_v:slider", "power_setpoint:out1:voltage_v:knob",
      "power_setpoint:out1:current_a:slider", "power_setpoint:out1:current_a:knob", "value:out1.v", "value:out1.on", "readouts:readouts"]));
    expect(BLP.panelsFor(psu, "device").map((p) => p.type)).toEqual(["power_output"]);
  });

  it("a camera with several cameras offers one picture panel each; capture is not a single action", () => {
    expect(BLP.panelsFor(camera, "bench").map((p) => p.type + ":" + p.key)).toEqual(["picture:capture:front", "picture:capture:desk", "action:get_info"]);
  });
});

describe("power supply outputs in the library", () => {
  const BLP = new Function(`${PANELS_JS}; return BLP;`)() as { panelsFor(dev: unknown, where?: string): { type: string; key: string }[] };
  const sw = (dev: unknown) => BLP.panelsFor(dev, "bench").filter((p) => p.type === "power_switch").map((p) => p.key);
  const base = { traits: ["power_output/1"], telemetry: [] };
  const single = { ...base, actions: [{ name: "get_status" }, { name: "set_output", input_schema: { properties: { voltage_v: {} } } }] };
  const multi = (id: unknown) => ({ ...base, actions: [{ name: "get_status" }, { name: "set_output", input_schema: { properties: { id, voltage_v: {} } } }] });

  it("a single-output supply gets one set of elements, named after its telemetry output if it has one", () => {
    expect(sw(single)).toEqual(["out1"]);
    expect(sw({ ...single, telemetry: [{ name: "main.v" }] })).toEqual(["main"]);
  });

  it("a supply with several outputs: the declared ids, else the telemetry ids, else none until its status is known", () => {
    expect(sw(multi({ type: "string", enum: ["ch1", "ch2"] }))).toEqual(["ch1", "ch2"]);
    expect(sw({ ...multi({ type: "string" }), telemetry: [{ name: "ch1.v" }, { name: "ch2.on" }] })).toEqual(["ch1", "ch2"]);
    expect(sw(multi({ type: "string" }))).toEqual([]);
  });
});

describe("setpoint element keys", () => {
  const BLP = new Function(`${PANELS_JS}; return BLP;`)() as { panelsFor(dev: unknown, where?: string): { type: string; key: string }[] };
  it("output ids with a colon keep it: the argument is after the last colon", () => {
    const dev = { traits: ["power_output/1"], telemetry: [], actions: [{ name: "get_status" }, { name: "set_output", input_schema: { properties: { id: { enum: ["rack:ch1"] }, voltage_v: {} } } }] };
    const keys = BLP.panelsFor(dev, "bench").filter((p) => p.type === "power_setpoint").map((p) => p.key);
    expect(keys).toEqual(["rack:ch1:voltage_v", "rack:ch1:voltage_v"]);
    const k = keys[0], cut = k.lastIndexOf(":");
    expect([k.slice(0, cut), k.slice(cut + 1)]).toEqual(["rack:ch1", "voltage_v"]);
  });
});
