// The remote screen's rules in the hub (PROTOCOL.md section 3.11).
import { describe, expect, it } from "vitest";
import { parseScreenFrame, screenInput, validateManifest } from "../src/protocol";

const base = { vendor: "v", model: "m", kind: "oscilloscope", description: "", supports_scpi: false, actions: [{ name: "emergency_stop", description: "", input_schema: { type: "object" }, mutating: true }] };

describe("remote screen", () => {
  it("is part of the manifest only when it is well formed", () => {
    expect(validateManifest({ ...base, remote_screen: { codec: "h264", width: 1024, height: 600 } }).remote_screen).toEqual({ codec: "h264", width: 1024, height: 600 });
    for (const bad of [{ codec: "vp8", width: 1024, height: 600 }, { codec: "h264", width: 0, height: 600 }, { codec: "h264", width: 1024.5, height: 600 }, "yes", null]) {
      expect(validateManifest({ ...base, remote_screen: bad }).remote_screen).toBeUndefined();
    }
  });
  it("reads binary frames: type 0x01, stream id, then data", () => {
    const f = parseScreenFrame(new Uint8Array([1, 0x12, 0x34, 0, 0, 0, 1, 0x65]).buffer);
    expect(f?.sid).toBe(0x1234);
    expect([...f!.payload]).toEqual([0, 0, 0, 1, 0x65]);
    expect(parseScreenFrame(new Uint8Array([2, 0, 1, 9]).buffer)).toBeNull();
    expect(parseScreenFrame(new Uint8Array([1, 0, 1]).buffer)).toBeNull();
  });
  it("passes only taps on the screen", () => {
    const s = { codec: "h264" as const, width: 1024, height: 600 };
    expect(screenInput({ type: "input", event: "down", x: 10.4, y: 599.6 }, s)).toEqual({ event: "down", x: 10, y: 600 });
    for (const bad of [{ event: "click", x: 1, y: 1 }, { event: "down", x: -1, y: 1 }, { event: "up", x: 1, y: 601 }, { event: "move", x: "1", y: 1 }, { event: "move", x: Infinity, y: 1 }, null]) {
      expect(screenInput(bad, s)).toBeNull();
    }
  });
});
