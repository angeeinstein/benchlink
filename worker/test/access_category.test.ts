// Access per category (camera, microphone, sensors, location): one setting for all actions of a
// category, each as far as the action allows.
import { describe, expect, it } from "vitest";
import { categoriesOf, categoryOverrides, manifestWithOverrides, validateManifest, type Access } from "../src/protocol";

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
