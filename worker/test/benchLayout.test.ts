// The app's bench layout rules (worker/app/src/benchLayout.ts).
import { describe, expect, it } from "vitest";
import { bottom, clampBox, inside, readingOrder, settle, type Frame, type Tile } from "../app/src/benchLayout";

const lim = { columns: 12, maxTileRows: 80, maxRows: 5121 };
const t = (id: string, x: number, y: number, w: number, h: number): Tile => ({ id, device: "d", type: "value", key: id, x, y, w, h });

describe("bench layout", () => {
  it("a moved tile keeps its place and pushes the others down; loose tiles close gaps", () => {
    const out = settle([t("a", 1, 1, 4, 4), t("b", 1, 3, 4, 4), t("c", 6, 9, 2, 2)], [], ["b"]); // b dropped onto a
    const by = Object.fromEntries(out.map((x) => [x.id, x]));
    expect(by.b.y).toBe(1); // moved up (gap closed), keeps first place
    expect(by.a.y).toBe(5); // pushed below b
    expect(by.c.y).toBe(1); // pulled up into the free rows
    for (const x of out) for (const y of out) if (x !== y) expect(x.x < y.x + y.w && y.x < x.x + x.w && x.y < y.y + y.h && y.y < x.y + x.h).toBe(false);
  });

  it("tiles inside a frame stay where they were put", () => {
    const f: Frame = { id: "f", label: "Supply", x: 1, y: 5, w: 6, h: 8 };
    const out = settle([t("a", 2, 7, 2, 2)], [f]);
    expect(out[0].y).toBe(7);
    expect(inside(out[0], f)).toBe(true);
  });

  it("clampBox keeps a box inside the grid", () => {
    expect(clampBox({ x: 11, y: 0, w: 5, h: 200 }, 80, lim)).toEqual({ x: 8, y: 1, w: 5, h: 80 });
    expect(clampBox({ x: -3, y: 3, w: 0, h: 0 }, 80, lim)).toEqual({ x: 1, y: 3, w: 1, h: 1 });
  });

  it("reading order: blocks top to bottom, left to right; a frame's tiles after its label", () => {
    const f: Frame = { id: "f", label: "Supply", x: 1, y: 1, w: 6, h: 10 };
    const tiles = [t("cam", 7, 1, 6, 10), t("v", 3, 2, 2, 3), t("s", 1, 2, 2, 3), t("below", 1, 12, 4, 3)];
    const o = readingOrder(tiles, [f]);
    expect(Object.entries(o).sort((a, b) => a[1] - b[1]).map(([id]) => id)).toEqual(["f", "s", "v", "cam", "below"]);
  });

  it("bottom is the row below everything", () => {
    expect(bottom([])).toBe(1);
    expect(bottom([t("a", 1, 3, 2, 4)])).toBe(7);
  });
});
