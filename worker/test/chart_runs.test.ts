// The app's telemetry charts: lines and min/max bands break at missing data and long gaps.
import { describe, expect, it } from "vitest";
import { gapFor, runs } from "../app/src/components/runs";

const ok = (p: { v: number | null }) => p.v != null;

describe("chart runs", () => {
  it("one run without gaps", () => {
    const pts = [0, 1, 2].map((t) => ({ t, v: t }));
    expect(runs(pts, ok, 5).map((r) => r.length)).toEqual([3]);
  });
  it("a missing value splits the run", () => {
    const pts = [{ t: 0, v: 1 }, { t: 1, v: null }, { t: 2, v: 3 }, { t: 3, v: 4 }];
    expect(runs(pts, ok, 5).map((r) => r.map((p) => p.t))).toEqual([[0], [2, 3]]);
  });
  it("a long time step splits the run", () => {
    const pts = [{ t: 0, v: 1 }, { t: 1, v: 1 }, { t: 100, v: 1 }];
    expect(runs(pts, ok, 30).map((r) => r.map((p) => p.t))).toEqual([[0, 1], [100]]);
  });
  it("no points, no runs", () => {
    expect(runs([] as { t: number; v: number | null }[], ok, 5)).toEqual([]);
  });
});

describe("chart gaps", () => {
  it("follow the selected window, so the hub's buckets of a long window stay one line", () => {
    const day = 24 * 3600_000, bucket = day / 600;
    const pts = Array.from({ length: 25 }, (_, i) => ({ t: day - 3600_000 + i * bucket, v: 1 }));
    expect(runs(pts, ok, gapFor(0, day))).toHaveLength(1);
    expect(gapFor(0, 60_000)).toBe(30000);
  });
});
