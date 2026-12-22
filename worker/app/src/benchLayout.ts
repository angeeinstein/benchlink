// Bench layout rules, shared by the bench page and its tests: a 12-column grid of tiles (24 px rows
// plus a 12 px gap); tiles never overlap; frames are drawn around tiles and carry them along.
export interface Box { x: number; y: number; w: number; h: number }
export interface Tile extends Box { id: string; device: string; type: string; key: string; opts?: Record<string, string | number | boolean> }
export interface Frame extends Box { id: string; label: string }
export interface Limits { columns: number; maxTileRows: number; maxRows: number }

export const overlaps = (a: Box, b: Box) => a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h;
/** The tile's centre lies inside the frame. */
export const inside = (t: Box, f: Box) => { const cx = t.x + t.w / 2, cy = t.y + t.h / 2; return cx > f.x && cx < f.x + f.w && cy > f.y && cy < f.y + f.h; };

export function clampBox<T extends Box>(t: T, maxH: number, lim: Limits): T {
  const w = Math.max(1, Math.min(lim.columns, t.w));
  const h = Math.max(1, Math.min(maxH, t.h));
  return { ...t, w, h, x: Math.max(1, Math.min(lim.columns - w + 1, t.x)), y: Math.max(1, Math.min(lim.maxRows, t.y)) };
}

/** Returns new positions: the given tiles keep their place, the others move down below whatever
 *  they hit; loose tiles (not in a frame) then move up into free rows above them. */
export function settle(tiles: Tile[], frames: Frame[], first: string[] = []): Tile[] {
  const out = tiles.map((t) => ({ ...t }));
  const firsts = out.filter((t) => first.includes(t.id));
  const order = [...firsts, ...out.filter((t) => !first.includes(t.id)).sort((a, b) => a.y - b.y || a.x - b.x)];
  const placed: Tile[] = [];
  for (const t of order) {
    for (let guard = 0; guard < 500; guard++) {
      const hit = placed.find((o) => overlaps(o, t));
      if (!hit) break;
      t.y = hit.y + hit.h;
    }
    placed.push(t);
  }
  for (const t of [...out].sort((a, b) => a.y - b.y)) {
    if (frames.some((f) => inside(t, f))) continue;
    while (t.y > 1) { t.y--; if (out.some((o) => o !== t && overlaps(o, t))) { t.y++; break; } }
  }
  return out;
}

/** The row below everything (where a new tile goes). */
export const bottom = (tiles: Box[]) => tiles.reduce((m, o) => Math.max(m, o.y + o.h), 1);

/** Phones: one column in reading order. Blocks (frames and loose tiles) top to bottom, left to
 *  right; a frame's tiles follow its label. Returns the CSS order per id. */
export function readingOrder(tiles: Tile[], frames: Frame[]): Record<string, number> {
  const byPos = (a: Box, b: Box) => a.y - b.y || a.x - b.x;
  const owner = new Map(tiles.map((t) => [t.id, frames.filter((f) => inside(t, f)).sort((a, b) => a.w * a.h - b.w * b.h)[0] ?? null]));
  const blocks: (Tile | Frame)[] = [...frames, ...tiles.filter((t) => !owner.get(t.id))].sort(byPos);
  const order: Record<string, number> = {};
  let i = 0;
  for (const b of blocks) {
    order[b.id] = i++;
    if ("label" in b) for (const t of tiles.filter((x) => owner.get(x.id) === b).sort(byPos)) order[t.id] = i++;
  }
  return order;
}

/** Default size of a new element: columns, rows. */
export function sizeOf(type: string, opts?: Record<string, unknown>): [number, number] {
  if (type === "control" && !opts?.style) return [3, 3]; // a switch
  if (type === "control" && opts?.style === "slider") return [4, 6]; // with room for the device's answer
  if (type === "power_setpoint" || type === "control") return opts?.style === "knob" ? [3, 7] : [4, 5];
  return ({ picture: [6, 12], power_output: [5, 11], power_switch: [3, 3], value: [2, 3], readouts: [4, 4], action: [3, 6], chart: [6, 8] } as Record<string, [number, number]>)[type] ?? [4, 6];
}
