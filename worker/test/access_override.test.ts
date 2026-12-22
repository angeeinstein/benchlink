// The owner's access levels (dashboard), e.g. a camera's picture mode: within what the device allows.
import { describe, expect, it } from "vitest";
import { accessError, accessOverrideError, effectiveAction, manifestWithOverrides, validateManifest, withAccessOverride } from "../src/protocol";

const m = validateManifest({
  actions: [
    { name: "capture", description: "picture", input_schema: { type: "object" }, mutating: false, access: "explicit", access_min: "normal" },
    { name: "set_limits", description: "limits", input_schema: { type: "object" }, mutating: true, access: "explicit" },
    { name: "read", description: "read", input_schema: { type: "object" }, mutating: false },
    { name: "emergency_stop", description: "stop", input_schema: { type: "object" }, mutating: true },
  ],
});
const spec = (n: string) => m.actions.find((a) => a.name === n)!;

describe("access overrides", () => {
  it("free mode for a camera: down to access_min", () => {
    expect(accessOverrideError(spec("capture"), "normal")).toBeNull();
    const free = withAccessOverride(spec("capture"), "normal");
    expect(free.access).toBeUndefined();
    expect(free.access_default).toBe("explicit");
    expect(accessError(free, "mcp", false)).toBeNull();
    // default: Claude needs confirm
    expect(accessError(spec("capture"), "mcp", false)).toContain("explicit");
  });

  it("never looser than the device allows", () => {
    expect(accessOverrideError(spec("set_limits"), "normal")).toContain("cannot be set looser than 'explicit'");
    expect(withAccessOverride(spec("set_limits"), "normal").access).toBe("explicit"); // ignored
  });

  it("always stricter, also to off", () => {
    for (const a of ["read", "capture", "set_limits"]) expect(accessOverrideError(spec(a), "none")).toBeNull();
    const off = withAccessOverride(spec("capture"), "none");
    expect(accessError(off, "dashboard", true)).toContain("cannot be run");
    expect(withAccessOverride(spec("read"), "dashboard").access).toBe("dashboard");
  });

  it("emergency_stop cannot be changed", () => {
    expect(accessOverrideError(spec("emergency_stop"), "none")).toContain("always allowed");
    expect(withAccessOverride(spec("emergency_stop"), "none").access).toBeUndefined();
  });

  it("unknown levels are refused", () => {
    expect(accessOverrideError(spec("read"), "sometimes")).toContain("unknown access level");
  });

  it("applies to the whole manifest", () => {
    const eff = manifestWithOverrides(m, { capture: "normal", read: "explicit", set_limits: "normal" });
    const by = Object.fromEntries(eff.actions.map((a) => [a.name, a.access ?? "normal"]));
    expect(by).toEqual({ capture: "normal", read: "explicit", set_limits: "explicit", emergency_stop: "normal" });
    // without a choice: the loosest level each action allows (a camera free, the limits still asked first)
    const def = Object.fromEntries(manifestWithOverrides(m, undefined).actions.map((a) => [a.name, a.access ?? "normal"]));
    expect(def).toEqual({ capture: "normal", read: "normal", set_limits: "explicit", emergency_stop: "normal" });
  });
  it("marks every owner choice, also one equal to the device's level; the default is the floor", () => {
    // ask first for a camera is the owner's choice now (free is the default): shown as theirs
    const ask = effectiveAction(spec("capture"), "explicit");
    expect([ask.access, ask.access_default]).toEqual(["explicit", "explicit"]);
    const free = effectiveAction(spec("capture"), undefined);
    expect([free.access, free.access_default]).toEqual([undefined, undefined]);
    expect(effectiveAction(spec("set_limits"), undefined).access).toBe("explicit");
    const off = effectiveAction(spec("set_limits"), "none");
    expect([off.access, off.access_default]).toEqual(["none", "explicit"]);
  });
});
