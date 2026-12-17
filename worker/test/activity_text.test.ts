// The app's audit log: identical requests in a row are folded; who and when as text.
import { describe, expect, it } from "vitest";
import { foldRuns, whenText, whoText } from "../app/src/activityText";
import type { AuditRow } from "../app/src/api";

const BASE = Date.parse("2026-12-17T12:00:00Z");
const row = (id: number, action: string, extra: Partial<AuditRow> = {}): AuditRow => ({
  id, ts: new Date(BASE - id * 1000).toISOString(), caller: "dashboard:alice", device_id: "psu", tool: "dashboard", action, args: "{}", ok: 1, error: null, duration_ms: 2, ...extra,
});

describe("audit log text", () => {
  it("folds identical successful requests in a row, newest first", () => {
    const g = foldRuns([row(1, "get_status"), row(2, "get_status"), row(3, "set_output"), row(4, "get_status")]);
    expect(g.map((x) => [x.row.action, x.count])).toEqual([["get_status", 2], ["set_output", 1], ["get_status", 1]]);
    expect(g[0].row.ts).toBe("2026-12-17T11:59:59.000Z");
    expect(g[0].oldest).toBe("2026-12-17T11:59:58.000Z");
  });
  it("keeps errors, other callers and other arguments apart", () => {
    const g = foldRuns([row(1, "run", { ok: 0, error: "x" }), row(2, "run", { ok: 0, error: "x" }), row(3, "run", { caller: "alice" }), row(4, "run", { args: '{"a":1}' })]);
    expect(g.map((x) => x.count)).toEqual([1, 1, 1, 1]);
  });
  it("names the dashboard and Claude", () => {
    expect(whoText(row(1, "run"))).toBe("dashboard · alice");
    expect(whoText(row(1, "run", { caller: "alice", tool: "call" }))).toBe("Claude · alice · call");
  });
  it("shows one time, or the span of a run", () => {
    const now = new Date().toISOString();
    expect(whenText(now, now, 1, 5)).toBe("just now · 5 ms");
    expect(whenText(now, now, 3, 5)).toBe("just now");
    expect(whenText(now, new Date(Date.now() - 600_000).toISOString(), 3, 5)).toBe("10 min ago – just now");
  });
});
