import { describe, expect, it } from "vitest";
import { safeNext } from "../src/nextpath";

describe("safeNext (return address after login)", () => {
  it("keeps app pages with their query", () => {
    expect(safeNext("/app/devices/mho934")).toBe("/app/devices/mho934");
    expect(safeNext("/app/benches/b1?edit=1")).toBe("/app/benches/b1?edit=1");
    expect(safeNext("/app/activity?device=psu&errors=1")).toBe("/app/activity?device=psu&errors=1");
  });
  it("refuses anything outside the app", () => {
    for (const bad of [null, "", "/", "/mcp", "https://evil.example/app/x", "//evil.example/app/", "/app//evil.example", "/app/\\evil", "/app/%2F%2Fevil", "/app/<script>", "/appx", "/app/" + "a".repeat(600)])
      expect(safeNext(bad as string | null)).toBeNull();
  });
});
