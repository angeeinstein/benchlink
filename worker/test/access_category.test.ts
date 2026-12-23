// Access per category (camera, microphone, sensors, location): one setting for all actions of a
// category, each as far as the action allows.
import { describe, expect, it } from "vitest";
import { agentMayRead, agentMayReadEvent, agentMayReadSomeEvents, categoriesOf, categoryOverrides, hasCategory, manifestWithOverrides, REST, scpiAccessError, accessError, validateManifest, withUses, type Access } from "../src/protocol";

const act = (name: string, extra: Record<string, unknown> = {}) => ({ name, description: name, input_schema: { type: "object" }, mutating: false, ...extra });
const m = validateManifest({
  actions: [
    act("capture", { access: "explicit", access_min: "normal", category: "camera" }),
    act("set_light", { mutating: true, category: "camera" }),
    act("camera_admin", { access: "dashboard", category: "camera" }),
    act("record_audio", { access: "explicit", access_min: "normal", category: "microphone" }),
    act("get_location", { access: "explicit", access_min: "normal", category: "location" }),
    act("get_info"),
    act("emergency_stop", { mutating: true }),
  ],
});
const levels = (ov: Record<string, Access>) => Object.fromEntries(manifestWithOverrides(m, ov).actions.map((a) => [a.name, a.access ?? "normal"]));

describe("an action that uses other categories", () => {
  const p = validateManifest({
    actions: [
      act("record_audio", { access: "explicit", access_min: "normal", category: "microphone" }),
      act("mic_admin", { access: "dashboard", category: "microphone" }),
      act("record", { category: "sensors" }),
      act("scan", { category: "bluetooth" }),
      act("session_start", {
        mutating: true, category: "sessions", uses: { audio: "microphone", sensors: "sensors", signal: "bluetooth", bad: "No Name", odd: 3 },
        input_schema: { type: "object", properties: { audio: { type: "boolean", default: false }, sensors: { type: "boolean", default: true }, signal: { type: "string" } } },
      }),
      act("emergency_stop", { mutating: true, uses: { x: "microphone" } }),
    ],
  });
  const start = (category: string, access: Access, args: unknown, source: "mcp" | "dashboard" = "mcp", confirmed = false) => {
    const now = manifestWithOverrides(p, categoryOverrides(p.actions, category, access, {}));
    return accessError(withUses(now, now.actions.find((a) => a.name === "session_start")!, args), source, confirmed);
  };

  it("keeps only valid names, none on emergency_stop", () => {
    expect(p.actions.find((a) => a.name === "session_start")!.uses).toEqual({ audio: "microphone", sensors: "sensors", signal: "bluetooth" });
    expect(p.actions.find((a) => a.name === "emergency_stop")!.uses).toBeUndefined();
  });

  it("follows the microphone's choice only with sound", () => {
    expect(start("microphone", "normal", { audio: true })).toBeNull();
    expect(start("microphone", "dashboard", { audio: true })).toContain("dashboard");
    expect(start("microphone", "dashboard", { audio: false })).toBeNull();
    expect(start("microphone", "dashboard", {})).toBeNull();
    expect(start("microphone", "dashboard", { audio: true }, "dashboard")).toBeNull();
    expect(start("microphone", "explicit", { audio: true })).toContain("confirm: true");
    expect(start("microphone", "explicit", { audio: true }, "mcp", true)).toBeNull();
  });

  it("an argument with a text counts when it is given", () => {
    expect(start("bluetooth", "dashboard", { signal: "wifi" })).toContain("dashboard");
    expect(start("bluetooth", "dashboard", {})).toBeNull();
    expect(start("bluetooth", "dashboard", { signal: "" })).toBeNull();
  });

  it("an argument left out counts with its default", () => {
    expect(start("sensors", "dashboard", {})).toContain("dashboard");
    expect(start("sensors", "dashboard", undefined)).toContain("dashboard");
    expect(start("sensors", "dashboard", { sensors: false, audio: true })).toBeNull();
  });
});

describe("access per category", () => {
  it("lists the categories in order", () => {
    expect(categoriesOf(m)).toEqual(["camera", "microphone", "location"]);
  });

  it("free: each action as loose as it allows; others untouched", () => {
    const ov = categoryOverrides(m.actions, "camera", "normal", {});
    const l = levels(ov);
    expect([l.capture, l.set_light, l.camera_admin]).toEqual(["normal", "normal", "dashboard"]); // the device keeps camera_admin stricter
    // AI agents are free by default where the device allows it (DEVICE_MODEL.md section 4)
    expect([l.record_audio, l.get_location, l.get_info]).toEqual(["normal", "normal", "normal"]);
    expect(ov).toEqual({}); // free is what it has without a choice: nothing stored
  });

  it("ask first, dashboard only and off: stricter is always possible", () => {
    expect(levels(categoryOverrides(m.actions, "camera", "explicit", {})).set_light).toBe("explicit");
    const off = levels(categoryOverrides(m.actions, "microphone", "none", {}));
    expect(off.record_audio).toBe("none");
    expect(levels(categoryOverrides(m.actions, "location", "dashboard", {})).get_location).toBe("dashboard");
  });

  it("back to the device's levels clears only that category; emergency_stop is never in one", () => {
    let ov = categoryOverrides(m.actions, "camera", "none", {});
    ov = categoryOverrides(m.actions, "microphone", "explicit", ov);
    ov = categoryOverrides(m.actions, "camera", null, ov);
    expect(ov).toEqual({ record_audio: "explicit" });
    expect(m.actions.find((a) => a.name === "emergency_stop")!.category).toBeUndefined();
  });

  it("works on a manifest with the owner's levels applied (access_default)", () => {
    const eff = manifestWithOverrides(m, { capture: "none" });
    // ask first is a choice now (free is the default): kept for each action that allows looser
    expect(categoryOverrides(eff.actions, "camera", "explicit", { capture: "none" })).toEqual({ capture: "explicit", set_light: "explicit" });
  });
});

// an instrument: no categories, so everything (and its raw SCPI) has one choice
const scope = validateManifest({
  supports_scpi: true,
  actions: [
    act("identify"),
    act("measure"),
    act("autoset", { mutating: true }),
    act("set_limits", { mutating: true, access: "explicit" }),
    act("reset_protection", { mutating: true, access: "dashboard" }),
    act("emergency_stop", { mutating: true }),
  ],
});
const of = (ov: Record<string, Access>) => Object.fromEntries(manifestWithOverrides(scope, ov).actions.map((a) => [a.name, a.access ?? "normal"]));

describe("one choice for an instrument", () => {
  it("ask first: only what changes it; reading stays free; the device's stricter levels stay", () => {
    const ov = categoryOverrides(scope.actions, REST, "explicit", {});
    expect(ov).toEqual({ scpi: "explicit", autoset: "explicit" });
    expect(of(ov)).toEqual({ identify: "normal", measure: "normal", autoset: "explicit", set_limits: "explicit", reset_protection: "dashboard", emergency_stop: "normal" });
  });
  it("no: nothing at all but the emergency stop; free clears it, raw SCPI included", () => {
    const ov = categoryOverrides(scope.actions, REST, "dashboard", {});
    expect(of(ov)).toEqual({ identify: "dashboard", measure: "dashboard", autoset: "dashboard", set_limits: "dashboard", reset_protection: "dashboard", emergency_stop: "normal" });
    expect(ov.scpi).toBe("dashboard");
    expect(categoryOverrides(scope.actions, REST, null, ov)).toEqual({});
    expect(categoryOverrides(scope.actions, REST, "normal", ov)).toEqual({});
  });
  it("covers only what has no category", () => {
    expect(categoryOverrides(m.actions, REST, "dashboard", {})).toEqual({ scpi: "dashboard", get_info: "dashboard" });
    expect(categoryOverrides(scope.actions, "camera", "dashboard", {})).toEqual({});
  });
  it("exists where there is something it covers", () => {
    expect([hasCategory(scope, REST), hasCategory(m, REST), hasCategory(m, "camera"), hasCategory(m, "laser")]).toEqual([true, true, true, false]);
    expect(hasCategory(validateManifest({ actions: [act("capture", { category: "camera" }), act("emergency_stop", { mutating: true })] }), REST)).toBe(false);
  });
  it("raw SCPI follows it", () => {
    for (const a of [undefined, "normal"] as const) expect(scpiAccessError(a, false, "mcp", false)).toBeNull();
    expect(scpiAccessError("explicit", true, "mcp", false)).toBeNull(); // a query
    expect(scpiAccessError("explicit", false, "mcp", false)).toMatch(/confirm: true/);
    expect(scpiAccessError("explicit", false, "mcp", true)).toBeNull();
    expect(scpiAccessError("dashboard", true, "mcp", true)).toMatch(/dashboard/);
    expect(scpiAccessError("dashboard", false, "dashboard", false)).toBeNull(); // a person has everything
    expect(scpiAccessError("none", true, "dashboard", true)).toMatch(/none/);
  });
  it("ask first also covers what the device itself declares explicit: a camera's picture is not loosened", () => {
    const cam = [act("capture", { access: "explicit", access_min: "normal" }), act("get_info")];
    expect(categoryOverrides(cam as never, REST, "explicit", { capture: "dashboard" })).toEqual({ scpi: "explicit", capture: "explicit" });
    // from No to Ask first: reading is free again
    expect(categoryOverrides(scope.actions, REST, "explicit", categoryOverrides(scope.actions, REST, "dashboard", {}))).toEqual({ scpi: "explicit", autoset: "explicit" });
  });
  it("telemetry and events follow the choice", () => {
    const read = (man: typeof m, c: Record<string, Access>, ch: string) => agentMayRead(man, c, ch);
    expect([read(scope, {}, "out1.v"), read(scope, { [REST]: "explicit" }, "out1.v"), read(scope, { [REST]: "dashboard" }, "out1.v"), read(scope, { [REST]: "none" }, "out1.v")]).toEqual([true, true, false, false]);
    const phone = validateManifest({ actions: [act("zero", { category: "sensors" }), act("record_audio", { category: "microphone" }), act("get_info"), act("emergency_stop", { mutating: true })] });
    expect([read(phone, { microphone: "dashboard" }, "tilt.pitch"), read(phone, { microphone: "dashboard" }, "sound.level"), read(phone, { sensors: "explicit" }, "tilt.pitch")]).toEqual([true, false, false]);
// a feature switched off on the phone since: the choice still covers what it sent before
    const noMic = { ...phone, actions: phone.actions.filter((a) => a.category !== "microphone") }, bare = { ...phone, actions: phone.actions.filter((a) => !a.category) };
    expect([read(noMic, { microphone: "dashboard" }, "sound.level"), read(noMic, { microphone: "dashboard" }, "tilt.pitch"), read(bare, { sensors: "dashboard" }, "tilt.pitch"), agentMayReadEvent(noMic, { microphone: "dashboard" }, "out_of_range:sound.level")]).toEqual([false, true, false, false]);
    const ev = (man: typeof m, c: Record<string, Access>, name = "protection_tripped") => agentMayReadEvent(man, c, name);
    expect([ev(scope, {}), ev(scope, { [REST]: "explicit" }), ev(scope, { [REST]: "dashboard" }), ev(phone, { microphone: "dashboard" })]).toEqual([true, true, false, true]);
    // everything a phone's owner can choose set to No (get_info alone has no choice of its own)
    expect(ev(phone, { microphone: "dashboard", sensors: "none" })).toBe(false);
    // "Everything else" set to No leaves the sensors' own alerts readable
    const withChannels = { ...phone, telemetry: [{ name: "tilt.pitch" }] };
    expect([agentMayReadSomeEvents(withChannels, { [REST]: "dashboard" }), agentMayReadSomeEvents(withChannels, { [REST]: "dashboard", sensors: "dashboard" }), agentMayReadSomeEvents(scope, { [REST]: "dashboard" }), agentMayReadSomeEvents(scope, {})]).toEqual([true, false, false, true]);
    // an event about a channel carries its value: it follows the channel
    expect([ev(phone, { sensors: "dashboard" }, "out_of_range:tilt.pitch"), ev(phone, { sensors: "explicit" }, "in_range:tilt.pitch"), ev(phone, { sensors: "dashboard" }, "out_of_range:sound.level"), ev(phone, {}, "out_of_range:tilt.pitch")]).toEqual([false, false, true, true]);
  });
});
