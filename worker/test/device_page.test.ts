// The device page for a camera: camera view, picture mode, access table, and a script that parses.
import { describe, expect, it } from "vitest";
import { devicePage, type DevicePageData } from "../src/control";
import { PANELS_JS } from "../src/panels";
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

  it("several cameras: the view lets you pick one", () => {
    const multi = { ...raw, actions: raw.actions.map((a) => (a.name === "capture" ? { ...a, input_schema: { type: "object", properties: { camera: { type: "string", enum: ["front", "desk"] } } } } : a)) };
    const d = JSON.parse(JSON.stringify({ m: validateManifest(multi) })).m;
    const html = devicePage({ login: "a", csrf: "t", device: { id: "c", label: "", online: true, last_seen: null, connected_since: null, read_only: false, agent_version: null },
      manifest: d, telemetry_latest: null, last_alert: null, keys: [], history: [], audit: [], events: [] });
    expect(html).toContain('<select id="shotCam"><option>front</option><option>desk</option></select>');
    expect(page()).not.toContain('<select id="shotCam">');
  });

  it("the page script parses", () => {
    for (const s of scripts(page())) expect(() => new Function(s)).not.toThrow();
  });
});

describe("device page for a power supply: panels", () => {
  const psu = {
    vendor: "benchlink",
    model: "psu",
    kind: "power_supply",
    description: "a supply",
    traits: ["power_output/1", "telemetry/1", "limits/1"],
    actions: [
      { name: "get_status", description: "status", input_schema: { type: "object" }, mutating: false, ui: { group: "Output" } },
      {
        name: "set_output",
        description: "set",
        input_schema: { type: "object", properties: { voltage_v: { type: "number", minimum: 0, maximum: 60, ui: { widget: "slider", unit: "V", step: 0.01 } } } },
        mutating: true,
        ui: { group: "Output" },
      },
      { name: "emergency_stop", description: "stop", input_schema: { type: "object" }, mutating: true },
    ],
    telemetry: [{ name: "out1.v", unit: "V" }],
  };
  const html = devicePage({
    login: "a",
    csrf: "t",
    device: { id: "psu1", label: "", online: true, last_seen: null, connected_since: null, read_only: false, agent_version: null },
    manifest: validateManifest(psu),
    telemetry_latest: { t: "2026-01-01T00:00:00Z", values: { "out1.v": 5 } },
    last_alert: null,
    keys: [],
    history: [],
    audit: [],
    events: [],
  });

  it("has the controls section, the panel library and the data the panels need", () => {
    expect(html).toContain('<section id="panelsBox" hidden><h2>Controls</h2>');
    expect(html).toContain("const BLP = ");
    expect(html).toContain('type: "power_output"');
    const data = JSON.parse(html.match(/<script type="application\/json" id="data">([\s\S]*?)<\/script>/)![1]);
    expect(data.traits).toContain("power_output/1");
    expect(data.telemetry_latest.values["out1.v"]).toBe(5);
  });

  it("the page script with the panels parses", () => {
    for (const s of scripts(html)) expect(() => new Function(s)).not.toThrow();
  });

  it("the dashboard asks before an action only when the device marks it confirm or explicit", () => {
    expect(html).toContain(`} else if (a.confirm && !confirm(`);
  });
});

describe("panel library", () => {
  // the library only touches the DOM when a panel is rendered
  const BLP = new Function(`${PANELS_JS}; return BLP;`)() as { decimals(step: number): number; snap(x: number, lo: number, hi: number, step: number): number; panelsFor(dev: unknown): { type: string }[] };

  it("keeps every decimal place of a declared step", () => {
    expect([0.25, 0.05, 0.01, 0.001, 0.1, 1, 1.5, 2, 1e-7, 2.5e-3].map((s) => BLP.decimals(s))).toEqual([2, 2, 2, 3, 1, 0, 1, 0, 7, 4]);
  });

  it("snaps to the step without leaving the limits", () => {
    expect(BLP.snap(80, 0, 5.006, 0.01)).toBe(5); // a limit off the grid: the last step inside it
    expect(BLP.snap(5.006, 0, 5.006, 0.01)).toBe(5);
    expect(BLP.snap(12.345, 0, 25, 0.01)).toBe(12.35);
    expect(BLP.snap(0.3, 0, 25, 0.25)).toBe(0.25);
    expect(BLP.snap(25, 0, 25, 0.01)).toBe(25); // a limit on the grid is reachable
    expect(BLP.snap(-3, 0.013, 1, 0.01)).toBe(0.02); // a minimum off the grid: the first step inside it
    expect(BLP.snap(0.7, 0, 1, 0.1)).toBe(0.7);
  });

  it("offers the power panel only to devices with power_output/1, get_status and set_output", () => {
    const actions = [{ name: "get_status" }, { name: "set_output" }];
    expect(BLP.panelsFor({ traits: ["power_output/1"], actions }).map((p) => p.type)).toEqual(["power_output"]);
    expect(BLP.panelsFor({ traits: [], actions })).toEqual([]);
    expect(BLP.panelsFor({ traits: ["power_output/1"], actions: [{ name: "get_status" }] })).toEqual([]);
  });
});
