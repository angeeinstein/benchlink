// The configuration file the dashboard offers for a new key (worker/app/src/agentConfig.ts).
import { describe, expect, it } from "vitest";
import { agentConfig, guessType } from "../app/src/agentConfig";

const k = { device_id: "s24", key: "bl_dev_x", hub_url: "wss://hub.example/device/connect" };

describe("agent configuration file", () => {
  it("a phone is one device with the chosen features and their options", () => {
    const all = agentConfig(k, "phone_app", "2026-12-19");
    expect(all).toContain('driver = "phone"');
    expect(all).toContain('features = ["camera", "sensors", "microphone"]');
    for (const t of ["[device.options.camera]", "[device.options.sensors]", "[device.options.microphone]"]) expect(all).toContain(t);
    expect(all).toMatch(/location = false\s+#/);
    const some = agentConfig(k, "phone_app", "2026-12-19", { features: ["camera", "sensors"], location: true });
    expect(some).toContain('features = ["camera", "sensors"]');
    expect(some).not.toContain("[device.options.microphone]");
    expect(some).toMatch(/location = true\s+#/);
    expect(some).toContain("For the benchlink app on the phone");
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
