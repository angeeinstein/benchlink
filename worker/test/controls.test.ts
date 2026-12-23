// Bench controls built from what a device declares (worker/src/panels.ts, panel type "control"), and
// the shared telemetry window of the charts.
import { describe, expect, it } from "vitest";
import { addSample } from "../app/src/series";
import { PANELS_JS } from "../src/panels";

// eslint-disable-next-line @typescript-eslint/no-implied-eval
const BLP = new Function(PANELS_JS + "\nreturn BLP;")() as {
  controlsOf(dev: unknown): { key: string; title: string; opts?: { style: string }; params: { action: string; arg: string; fixed: Record<string, unknown> } }[];
};
const act = (name: string, properties: Record<string, unknown>, extra: Record<string, unknown> = {}, required = Object.keys(properties)) =>
  ({ name, description: name, mutating: true, input_schema: { type: "object", properties, required }, ...extra });
const of = (...actions: unknown[]) => BLP.controlsOf({ id: "d", actions, traits: [], telemetry: [{ name: "fan.percent" }, { name: "lamp2.level" }] });
const titles = (...actions: unknown[]) => of(...actions).map((c) => c.title);

describe("bench controls", () => {
  it("a boolean is a switch, a whole number with limits a slider or a knob", () => {
    expect(of(act("set_pump", { on: { type: "boolean" } }))).toEqual([{ key: "set_pump|on", title: "Set pump", params: { action: "set_pump", arg: "on", fixed: {} } }]);
    expect(titles(act("set_fan", { percent: { type: "integer", minimum: 0, maximum: 100, ui: { channel: "fan.percent" } } }, { ui: { label: "Fan" } }))).toEqual(["Fan (slider)", "Fan (knob)"]);
  });
  it("a second argument with a few choices gives one control per choice", () => {
    const c = of(act("set_relay", { relay: { type: "string", enum: ["1", "2"] }, on: { type: "boolean" } }, { ui: { label: "Relay" } }));
    expect(c.map((x) => [x.key, x.title, x.params.fixed])).toEqual([['set_relay|on|"1"', "Relay 1", { relay: "1" }], ['set_relay|on|"2"', "Relay 2", { relay: "2" }]]);
  });
  it("several arguments of one action are named", () => {
    expect(titles(act("set_lamp", { on: { type: "boolean" }, level: { type: "integer", minimum: 0, maximum: 10 } }, {}, []))).toEqual(["Set lamp · On", "Set lamp · Level (slider)"]);
  });
  it("a knob only where the device reports the value, also per choice", () => {
    const level = (channel: string) => ({ type: "integer", minimum: 0, maximum: 10, ui: { channel } });
    expect(titles(act("a", { level: level("no.such.channel") }))).toEqual(["A (slider)"]);
    expect(titles(act("dim", { lamp: { type: "integer", enum: [1, 2] }, level: level("lamp{lamp}.level") }))).toEqual(["Dim 1 (slider)", "Dim 2 (slider)", "Dim 2 (knob)"]);
  });
  it("leaves out what cannot be one control", () => {
    expect(of(
      act("capture", { width: { type: "integer", minimum: 64, maximum: 4096 }, flash: { type: "boolean" } }, { mutating: false }, []),
      act("emergency_stop", { on: { type: "boolean" } }),
      act("off", { on: { type: "boolean" } }, { access: "none" }),
      act("asks", { on: { type: "boolean" } }, { confirm: true }),
      act("self_test", { on: { type: "boolean" } }, { advanced: true }),
      act("needs_text", { on: { type: "boolean" }, name: { type: "string" } }),
      act("needs_two", { on: { type: "boolean" }, a: { type: "string", enum: ["x"] }, b: { type: "string", enum: ["y"] } }),
      act("no_limits", { v: { type: "number" } }),
      act("no_step", { ohms: { type: "number", minimum: 0.01, maximum: 100000 } }),
      act("typed", { v: { type: "number", minimum: 0, maximum: 1, ui: { widget: "number", step: 0.1 } } }),
      act("too_fine", { hz: { type: "integer", minimum: 1, maximum: 40000000 } }),
      act("plain", {}),
    )).toEqual([]);
  });
  it("a power supply's set_output has its own elements", () => {
    const dev = { id: "psu", traits: ["power_output/1"], telemetry: [], actions: [act("get_status", {}), act("set_output", { enabled: { type: "boolean" } })] };
    expect(BLP.controlsOf(dev)).toEqual([]);
  });
});

describe("the charts' window", () => {
  it("adds live samples, drops what left the window and repeats of the same value", () => {
    const min = 60_000, w = 10 * min; // a resolution of 1 s
    let s = addSample({}, 0, { a: 1, b: 0 }, w);
    s = addSample(s, 250, { a: 1, b: 1 }, w); // a unchanged within 1 s: no point; b changed: a step
    expect(s).toEqual({ a: [{ t: 0, v: 1 }], b: [{ t: 0, v: 0 }, { t: 250, v: 1 }] });
    expect(addSample(s, 100, { b: 5 }, w)).toEqual(s); // older than the newest: ignored
    s = addSample(s, w + 100, { a: 2, b: 1 }, w);
    expect(s.b.map((p) => p.t)).toEqual([250, w + 100]);
  });
});
