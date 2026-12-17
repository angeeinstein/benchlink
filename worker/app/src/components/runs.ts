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
