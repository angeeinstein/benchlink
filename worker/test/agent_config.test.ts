// The configuration file the dashboard offers for a new key (worker/app/src/agentConfig.ts).
import { describe, expect, it } from "vitest";
import { agentConfig, guessType } from "../app/src/agentConfig";

const k = { device_id: "s24", key: "bl_dev_x", hub_url: "wss://hub.example/device/connect" };

describe("agent configuration file", () => {
  it("a phone is one device; what it shares is chosen in the app, not in the file", () => {
    const f = agentConfig(k, "phone_app", "2026-12-20");
    expect(f).toContain('driver = "phone"');
    expect(f).not.toContain("features");
    expect(f).not.toContain("[device.options");
    expect(f).toContain("Phone tab");
    expect(f).toContain("For the benchlink app on the phone");
  });

  it("a serial instrument at the phone stays a device of its own", () => {
    const s = agentConfig(k, "serial_app", "2026-12-19");
    expect(s).toContain('driver = "serial"');
    expect(s).not.toContain("features");
  });

  it("guesses a phone from the device id", () => {
    expect(guessType("galaxy-phone")).toBe("phone_app");
    expect(guessType("bench-level")).toBe("phone_app");
    expect(guessType("phone-mic")).toBe("phone_app");
    expect(guessType("sim-mic")).toBe("sim_microphone");
    expect(guessType("usb-psu")).toBe("serial_app");
    expect(guessType("desk-cam")).toBe("camera");
    expect(guessType("mho954")).toBe("rigol_mho");
  });
});
