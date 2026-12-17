// Splits time-ordered points into runs: a point that fails `ok` (missing data) or a time step longer
// than `gap` ends a run. Charts draw each run on its own, so nothing is drawn across a gap.
export function runs<T extends { t: number }>(pts: T[], ok: (p: T) => boolean, gap: number): T[][] {
  const out: T[][] = [];
  let cur: T[] = [], prev: number | null = null;
  for (const p of pts) {
    if (!ok(p)) { if (cur.length) out.push(cur); cur = []; prev = null; continue; }
    if (prev != null && p.t - prev > gap && cur.length) { out.push(cur); cur = []; }
    cur.push(p); prev = p.t;
  }
  if (cur.length) out.push(cur);
  return out;
}

/** The longest step that still counts as continuous data, for a chart of the window [from, to]:
 *  30 s, or 1/200 of the window (the hub aggregates long windows into ~600 buckets). */
export const gapFor = (from: number, to: number) => Math.max(30000, (to - from) / 200);
