// actions[].history: results kept in the measurement history although the action is mutating.
import { describe, expect, it } from "vitest";
import { validateManifest } from "../src/protocol";

describe("manifest history flag", () => {
  it("is kept only when true", () => {
    const m = validateManifest({
      actions: [
        { name: "measure", description: "m", input_schema: { type: "object" }, mutating: true, history: true },
        { name: "run", description: "r", input_schema: { type: "object" }, mutating: true, history: "yes" },
        { name: "emergency_stop", description: "s", input_schema: { type: "object" }, mutating: true },
      ],
    });
    expect(m.actions.find((a) => a.name === "measure")!.history).toBe(true);
    expect("history" in m.actions.find((a) => a.name === "run")!).toBe(false);
  });
});
