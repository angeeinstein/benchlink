// The device page for a camera: camera view, picture mode, access table, and a script that parses.
import { describe, expect, it } from "vitest";
import { devicePage, type DevicePageData } from "../src/control";
import { manifestWithOverrides, validateManifest } from "../src/protocol";

const raw = {
  vendor: "benchlink",
  model: "webcam",
  kind: "camera",
  description: "a camera",
  traits: ["camera/1"],
  actions: [
    { name: "capture", description: "take a picture", input_schema: { type: "object" }, mutating: false, access: "explicit", access_min: "normal" },
    { name: "get_info", description: "info", input_schema: { type: "object" }, mutating: false },
    { name: "emergency_stop", description: "stop", input_schema: { type: "object" }, mutating: true },
  ],
};

function page(overrides?: Record<string, "normal" | "explicit" | "dashboard" | "none">): string {
  const d: DevicePageData = {
    login: "alice",
    csrf: "tok",
    device: { id: "cam1", label: "", online: true, last_seen: null, connected_since: null, read_only: false, agent_version: "x" },
    manifest: manifestWithOverrides(validateManifest(raw), overrides),
    telemetry_latest: null,
    last_alert: null,
    keys: [],
    history: [],
    audit: [],
    events: [],
  };
  return devicePage(d);
}

function scripts(html: string): string[] {
  return [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)].map((m) => m[1]);
}

describe("device page for a camera", () => {
  it("shows the camera view with the picture mode, default: only when you ask", () => {
    const html = page();
    expect(html).toContain("<h2>Camera</h2>");
    expect(html).toContain("Take picture");
    expect(html).toMatch(/value="explicit"><button title="[^"]*" class="primary" disabled>Only when you ask/);
    expect(html).toMatch(/value="normal"><button title="[^"]*">Free/);
    expect(html).toContain(">Off</button>");
    expect(html).toContain("Who may run what");
    const data = JSON.parse(html.match(/<script type="application\/json" id="data">([\s\S]*?)<\/script>/)![1]);
    expect(data.view).toEqual({ action: "capture", access: "explicit" });
  });

  it("free mode is shown as the current one", () => {
    const html = page({ capture: "normal" });
    expect(html).toMatch(/value="normal"><button title="[^"]*" class="primary" disabled>Free/);
    expect(html).toContain("your setting");
  });

  it("the page script parses", () => {
    for (const s of scripts(page())) expect(() => new Function(s)).not.toThrow();
  });
});
