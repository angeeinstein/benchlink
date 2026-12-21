// The configuration file the dashboard offers for a new key (worker/app/src/agentConfig.ts).
import { describe, expect, it } from "vitest";
import { agentConfig, connectLinks, guessType } from "../app/src/agentConfig";

const k = { device_id: "s24", key: "bl_dev_x", hub_url: "wss://hub.example/device/connect" };

describe("agent configuration file", () => {
  it("a phone is one device; what it shares is chosen in the app, not in the file", () => {
    const f = agentConfig(k, "phone_app", "2026-12-20");
    expect(f).toContain('driver = "phone"');
    expect(f).not.toContain("features");
    expect(f).not.toContain("[device.options");
    expect(f).toContain("in the app (This phone)");
    expect(f).toContain("For the benchlink app on the phone");
  });

  it("a serial instrument at the phone stays a device of its own", () => {
    const s = agentConfig(k, "serial_app", "2026-12-19");
    expect(s).toContain('driver = "serial"');
    expect(s).not.toContain("features");
  });

  it("a USBTMC instrument at the phone is a usbtmc device", () => {
    const s = agentConfig(k, "usbtmc_app", "2026-12-21");
    expect(s).toContain('driver = "usbtmc"');
    expect(s).toContain('usb = ""');
    expect(s).not.toContain("baud");
    expect(guessType("scope-usbtmc")).toBe("usbtmc_app");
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

describe("connect links", () => {
  it("carry the device's address, id and key after '#' (never sent to the server), for a phone or an instrument at it", () => {
    const l = connectLinks(k, "phone_app", "https://bench.example/", "https://dl.example/app.apk")!;
    expect(l.page.startsWith("https://bench.example/connect#")).toBe(true);
    const q = new URLSearchParams(l.page.split("#")[1]);
    expect([q.get("hub"), q.get("id"), q.get("key"), q.get("type")]).toEqual([k.hub_url, "s24", "bl_dev_x", "phone"]);
    expect(l.app.startsWith("benchlink://connect?")).toBe(true);
    expect(l.intent).toContain("#Intent;scheme=benchlink;package=io.github.angeeinstein.benchlink;S.browser_fallback_url=https%3A%2F%2Fdl.example%2Fapp.apk;end");
    expect(new URLSearchParams(connectLinks(k, "serial_app", "https://b", "x")!.app.split("?")[1]).get("type")).toBe("serial");
    expect(new URLSearchParams(connectLinks(k, "usbtmc_app", "https://b", "x")!.app.split("?")[1]).get("type")).toBe("usbtmc");
    expect(connectLinks(k, "rigol_mho_app", "https://b", "x")).toBeNull();
  });
});
