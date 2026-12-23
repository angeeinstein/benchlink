// Pairing (src/pairing.ts): device ids from names, free ids, states, requests, the link.
import { describe, expect, it } from "vitest";
import { bearerKey, deviceIdFromName, freeDeviceId, newPairCode, PAIR_PATH, pairingState, pairLink, parseInstrumentRequest, parsePairRequest } from "../src/pairing";
import { DEVICE_ID_RE } from "../src/protocol";

describe("deviceIdFromName", () => {
  it("makes a device id from what a device calls itself", () => {
    expect(deviceIdFromName("Galaxy S24 Ultra")).toBe("galaxy-s24-ultra");
    expect(deviceIdFromName("galaxy-s24-ultra")).toBe("galaxy-s24-ultra");
    expect(deviceIdFromName("  RIGOL  MHO934 ")).toBe("rigol-mho934");
    expect(deviceIdFromName("Pixel 4a (5G)")).toBe("pixel-4a-5g");
    expect(deviceIdFromName("Bürotelefon")).toBe("burotelefon");
    expect(deviceIdFromName("lab_pc")).toBe("lab_pc");
  });
  it("falls back to 'device' when nothing usable is left", () => {
    expect(deviceIdFromName("")).toBe("device");
    expect(deviceIdFromName("!!!")).toBe("device");
    expect(deviceIdFromName("日本語")).toBe("device");
  });
  it("keeps ids valid and leaves room for a number", () => {
    const id = deviceIdFromName("x".repeat(200));
    expect(id.length).toBe(60);
    expect(DEVICE_ID_RE.test(freeDeviceId(id, new Set([id])))).toBe(true);
    expect(deviceIdFromName("-_-abc-_-")).toBe("abc");
    expect(deviceIdFromName("a" + "-".repeat(59) + "b")).toBe("a-b");
  });
});

describe("freeDeviceId", () => {
  it("adds the first free number", () => {
    expect(freeDeviceId("phone", new Set())).toBe("phone");
    expect(freeDeviceId("phone", new Set(["phone"]))).toBe("phone-2");
    expect(freeDeviceId("phone", new Set(["phone", "phone-2", "phone-3"]))).toBe("phone-4");
  });
});

describe("pairingState", () => {
  const now = "2026-12-21T12:00:00.000Z";
  it("waits until it expires", () => {
    expect(pairingState({ expires_at: "2026-12-21T12:05:00.000Z", used_at: null, cancelled_at: null, device_id: null }, now)).toBe("waiting");
    expect(pairingState({ expires_at: "2026-12-21T11:59:59.999Z", used_at: null, cancelled_at: null, device_id: null }, now)).toBe("expired");
  });
  it("tells a paired device from a cancelled link", () => {
    expect(pairingState({ expires_at: "2026-12-21T11:00:00.000Z", used_at: "2026-12-21T10:56:00.000Z", cancelled_at: null, device_id: "phone" }, now)).toBe("paired");
    expect(pairingState({ expires_at: "2026-12-21T12:05:00.000Z", used_at: "2026-12-21T11:58:00.000Z", cancelled_at: "2026-12-21T11:58:00.000Z", device_id: null }, now)).toBe("cancelled");
  });
  it("is not final while benchlink creates the device for a claimed link", () => {
    expect(pairingState({ expires_at: "2026-12-21T12:05:00.000Z", used_at: "2026-12-21T11:59:59.000Z", cancelled_at: null, device_id: null }, now)).toBe("pairing");
  });
});

describe("parsePairRequest", () => {
  const token = "AbCdEfGhIjKlMnOpQrSt_-";
  it("takes the secret, a name and a label", () => {
    expect(parsePairRequest({ token, name: " Galaxy S24 Ultra ", label: "on the bench" })).toEqual({ token, name: "Galaxy S24 Ultra", label: "on the bench" });
    expect(parsePairRequest({ token })).toEqual({ token, name: "", label: "" });
  });
  it("refuses what is not a pairing secret", () => {
    expect("error" in parsePairRequest(null)).toBe(true);
    expect("error" in parsePairRequest("x")).toBe(true);
    expect("error" in parsePairRequest({ token: "short" })).toBe(true);
    expect("error" in parsePairRequest({ token: token + "x" })).toBe(true);
    expect("error" in parsePairRequest({ token: "AbCdEfGhIjKlMnOpQrSt=/" })).toBe(true);
  });
  it("cuts long names", () => {
    const r = parsePairRequest({ token, name: "n".repeat(500), label: "l".repeat(500) });
    expect("error" in r ? 0 : r.name.length + r.label.length).toBe(200);
  });
});

describe("pairLink", () => {
  it("puts the secret after '#', so browsers never send it", () => {
    expect(pairLink("https://bench.example.com/", "AbCdEfGhIjKlMnOpQrSt_-")).toBe("https://bench.example.com" + PAIR_PATH + "#AbCdEfGhIjKlMnOpQrSt_-");
  });
});

describe("instruments behind a gateway (DEVICE_MODEL.md section 2)", () => {
  it("reads the gateway's request", () => {
    expect(parseInstrumentRequest({ name: " rd6024 ", label: "Riden RD6024, Modbus RTU" })).toEqual({ name: "rd6024", label: "Riden RD6024, Modbus RTU" });
    expect(parseInstrumentRequest({ name: "x".repeat(300) })).toEqual({ name: "x".repeat(100), label: "" });
    expect("error" in parseInstrumentRequest({})).toBe(true);
    expect("error" in parseInstrumentRequest(null)).toBe(true);
  });
  it("takes the gateway's own key from Authorization", () => {
    expect(bearerKey("Bearer bl_dev_abcdefghijklmnop")).toBe("bl_dev_abcdefghijklmnop");
    expect(bearerKey("Bearer short")).toBeNull();
    expect(bearerKey("Basic abcdefghijklmnopqrstuv")).toBeNull();
    expect(bearerKey(undefined)).toBeNull();
  });
});

describe("the code for typing", () => {
  it("is 8 digits, with leading zeros, and even over the whole range", () => {
    expect(newPairCode(() => 42)).toBe("00000042");
    const values = [4_294_967_295, 4_200_000_000, 4_199_999_999];
    expect(newPairCode(() => values.shift()!)).toBe("99999999"); // the first two are drawn again
    expect(newPairCode()).toMatch(/^\d{8}$/);
  });
  it("is accepted as it is shown; another number of digits is not", () => {
    for (const token of ["12345678", "1234 5678", " 1234-5678 "]) expect(parsePairRequest({ token, name: "psu" })).toMatchObject({ token: "12345678" });
    for (const token of ["1234567", "123456789", ""]) expect(parsePairRequest({ token, name: "psu" })).toHaveProperty("error");
  });
});
