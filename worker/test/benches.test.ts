// Bench layouts: what the server accepts (src/benches.ts), and which panels the bench offers.
import { describe, expect, it } from "vitest";
import { cleanName, parseLayout, validateLayout } from "../src/benches";
import { PANELS_JS } from "../src/panels";

const tile = (over: Record<string, unknown> = {}) => ({ id: "t1", device: "psu1", type: "power_output", key: "power_output", x: 1, y: 1, w: 4, h: 10, ...over });

describe("validateLayout", () => {
  it("accepts a normal layout and drops unknown fields", () => {
    const v = validateLayout({ tiles: [tile({ extra: 1 }), tile({ id: "t2", device: "cam", type: "picture", key: "capture:front", x: 5, w: 8 })], other: true });
    expect(v).toEqual({ tiles: [tile(), tile({ id: "t2", device: "cam", type: "picture", key: "capture:front", x: 5, w: 8 })] });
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
    expect(validateLayout({ tiles })).toEqual({ tiles });
  });

  it("parseLayout falls back to an empty bench for broken stored JSON", () => {
    expect(parseLayout("not json")).toEqual({ tiles: [] });
    expect(parseLayout(JSON.stringify({ tiles: [tile({ w: 99 })] }))).toEqual({ tiles: [] });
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

  it("a camera with several cameras offers one picture panel each; capture is not a single action", () => {
    expect(BLP.panelsFor(camera, "bench").map((p) => p.type + ":" + p.key)).toEqual(["picture:capture:front", "picture:capture:desk", "action:get_info"]);
  });
});
