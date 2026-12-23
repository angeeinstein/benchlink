// The shared protocol test cases in protocol/cases/ (also used by the device test tool,
// agent/benchlink_agent/rules.py), so the hub and the tool apply the same rules.
import { describe, expect, it } from "vitest";
import manifestCases from "../../protocol/cases/manifest.json";
import telemetryCases from "../../protocol/cases/telemetry.json";
import { ProtocolError, parseTelemetry, validateManifest } from "../src/protocol";

type Expect = Record<string, unknown>;

function thrown(fn: () => unknown): ProtocolError {
  try {
    fn();
  } catch (e) {
    expect(e).toBeInstanceOf(ProtocolError);
    return e as ProtocolError;
  }
  throw new Error("expected a ProtocolError");
}

describe("shared manifest cases", () => {
  for (const c of manifestCases.cases as { name: string; manifest: unknown; valid: boolean; code?: string; error?: string; expect?: Expect }[]) {
    it(c.name, () => {
      if (!c.valid) {
        const err = thrown(() => validateManifest(c.manifest));
        expect(err.code).toBe(c.code);
        expect(err.message).toContain(c.error);
        return;
      }
      const m = validateManifest(c.manifest);
      const e = c.expect ?? {};
      if ("actions" in e) expect(m.actions.map((a) => a.name)).toEqual(e.actions);
      if ("kind" in e) expect(m.kind).toBe(e.kind);
      if ("vendor" in e) expect(m.vendor).toBe(e.vendor);
      if ("supports_scpi" in e) expect(m.supports_scpi).toBe(e.supports_scpi);
      if ("local_url" in e) expect(m.local_url ?? null).toEqual(e.local_url);
      if ("traits" in e) expect(m.traits ?? null).toEqual(e.traits);
      if ("telemetry" in e) expect(m.telemetry?.map((t) => t.name) ?? null).toEqual(e.telemetry);
      if ("access" in e) {
        const access = Object.fromEntries(m.actions.filter((a) => a.access).map((a) => [a.name, a.access]));
        expect(access).toEqual(e.access);
      }
      if ("access_min" in e) {
        expect(Object.fromEntries(m.actions.filter((a) => a.access_min).map((a) => [a.name, a.access_min]))).toEqual(e.access_min);
      }
      if ("concurrent" in e) expect(m.actions.filter((a) => a.concurrent).map((a) => a.name)).toEqual(e.concurrent);
      if ("advanced" in e) expect(m.actions.filter((a) => a.advanced).map((a) => a.name)).toEqual(e.advanced);
      if ("check_action" in e) expect(Object.fromEntries(m.actions.filter((a) => a.check_action).map((a) => [a.name, a.check_action]))).toEqual(e.check_action);
      if ("category" in e) expect(Object.fromEntries(m.actions.filter((a) => a.category).map((a) => [a.name, a.category]))).toEqual(e.category);
      if ("mutating" in e) expect(Object.fromEntries(m.actions.map((a) => [a.name, a.mutating]))).toEqual(e.mutating);
      if ("schemas" in e) {
        for (const [name, schema] of Object.entries(e.schemas as Record<string, unknown>)) {
          expect(m.actions.find((a) => a.name === name)?.input_schema).toEqual(schema);
        }
      }
    });
  }
});

describe("shared telemetry cases", () => {
  const now = 1765862400_000;
  for (const c of telemetryCases.cases as { name: string; message: Record<string, unknown>; valid: boolean; code?: string; error?: string; count?: number; values?: Record<string, unknown> }[]) {
    it(c.name, () => {
      if (!c.valid) {
        const err = thrown(() => parseTelemetry(c.message, now));
        expect(err.code).toBe(c.code);
        expect(err.message).toContain(c.error);
        return;
      }
      const samples = parseTelemetry(c.message, now);
      expect(samples.length).toBe(c.count);
      if (c.values) expect(samples[0].v).toEqual(c.values);
    });
  }
});
