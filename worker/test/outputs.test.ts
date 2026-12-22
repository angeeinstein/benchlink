// STOP only where there are outputs (docs/DEVICE_MODEL.md section 5): the manifest's "outputs": false.
import { describe, expect, it } from "vitest";
import { validateManifest } from "../src/protocol";

const base = { actions: [{ name: "emergency_stop", description: "stop", input_schema: { type: "object" }, mutating: true }] };

describe("outputs", () => {
  it("keeps outputs: false, the only value that means anything", () => {
    expect(validateManifest({ ...base, outputs: false }).outputs).toBe(false);
  });
  it("anything else is a device with outputs (the safe side: it keeps its STOP)", () => {
    for (const v of [undefined, true, "false", 0, null]) expect(validateManifest({ ...base, outputs: v }).outputs).toBeUndefined();
  });
});
