// The device's alert banner shows the current state (src/alerts.ts).
import { describe, expect, it } from "vitest";
import { activeAlert, parseClears, WARNING_BANNER_MS } from "../src/alerts";

const at = (min: number) => new Date(Date.UTC(2026, 11, 18, 3, 0) + min * 60_000).toISOString();
const now = Date.parse(at(30));
type E = { ts: string; name: string; level?: "info" | "warning" | "alarm"; clears?: string[] };
const ev = (min: number, name: string, level: E["level"], clears?: string[]): E => ({ ts: at(min), name, level, ...(clears ? { clears } : {}) });

describe("device alert", () => {
  it("is the newest active alarm, before any warning", () => {
    const trip = ev(0, "protection_tripped", "alarm");
    expect(activeAlert([trip, ev(10, "limits_changed", "warning")], null, now)).toBe(trip);
  });
  it("is cleared by a later event that says so (protection_reset), and the warning shows again", () => {
    const warn = ev(5, "setpoint_refused", "warning");
    expect(activeAlert([ev(0, "protection_tripped", "alarm"), warn, ev(10, "protection_reset", "info", ["protection_tripped"])], null, now)).toBe(warn);
    // a trip after the reset is active again
    const again = ev(20, "protection_tripped", "alarm");
    expect(activeAlert([ev(0, "protection_tripped", "alarm"), ev(10, "protection_reset", "info", ["protection_tripped"]), again], null, now)).toBe(again);
  });
  it("lets a warning expire and hides what was acknowledged", () => {
    expect(activeAlert([ev(30 - WARNING_BANNER_MS / 60_000 - 1, "limits_changed", "warning")], null, now)).toBeNull();
    expect(activeAlert([ev(0, "protection_tripped", "alarm")], at(1), now)).toBeNull();
    const later = ev(2, "protection_tripped", "alarm");
    expect(activeAlert([ev(0, "protection_tripped", "alarm"), later], at(1), now)).toBe(later);
    expect(activeAlert([ev(0, "done", "info"), ev(1, "old", undefined)], null, now)).toBeNull();
  });
  it("reads clears from an event message", () => {
    expect(parseClears(["protection_tripped", 3, "", "x".repeat(65)])).toEqual(["protection_tripped"]);
    expect(parseClears("protection_tripped")).toBeUndefined();
    expect(parseClears([])).toBeUndefined();
  });
});
