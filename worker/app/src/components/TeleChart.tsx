// One telemetry channel over a time window: a line, and for long windows the min/max band.
import { fmtNum } from "../util";

export interface Pt { t: number; v: number | null; lo?: number | null; hi?: number | null }

const clock = (ms: number, secs: boolean) => new Date(ms).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: secs ? "2-digit" : undefined });

export function TeleChart({ title, pts, from, to }: { title: string; pts: Pt[]; from: number; to: number }) {
  const W = 540, H = 180, L = 56, R = 10, TP = 22, B = 22;
  let vmin = Infinity, vmax = -Infinity;
  for (const p of pts) for (const x of [p.v, p.lo, p.hi]) if (x != null && isFinite(x)) { if (x < vmin) vmin = x; if (x > vmax) vmax = x; }
  const empty = vmin === Infinity;
  if (!empty && vmin === vmax) { const d = Math.abs(vmin) * 0.05 || 1; vmin -= d; vmax += d; }
  if (!empty) { const pad = (vmax - vmin) * 0.08; vmin -= pad; vmax += pad; }
  const x = (t: number) => L + ((t - from) / (to - from || 1)) * (W - L - R);
  const y = (v: number) => H - B - ((v - vmin) / (vmax - vmin)) * (H - B - TP);
  // a gap longer than 30 s (or 1/200 of the window) breaks the line
  const gap = Math.max(30000, (to - from) / 200);
  const segs: string[][] = [];
  let seg: string[] = [], prev: number | null = null;
  for (const p of pts) {
    if (p.v == null || !isFinite(p.v)) { if (seg.length) segs.push(seg); seg = []; prev = null; continue; }
    if (prev != null && p.t - prev > gap) { segs.push(seg); seg = []; }
    seg.push(x(p.t).toFixed(1) + "," + y(p.v).toFixed(1)); prev = p.t;
  }
  if (seg.length) segs.push(seg);
  const band = pts.filter((p) => p.lo != null && p.hi != null);
  const secs = to - from <= 3600_000;
  return (
    <svg class="tplot" viewBox={`0 0 ${W} ${H}`} role="img" aria-label={title}>
      <text x={L} y="15" font-size="13" fill="currentColor" font-weight="600">{title}</text>
      <rect x={L} y={TP} width={W - L - R} height={H - B - TP} fill="none" stroke="currentColor" stroke-opacity="0.2" />
      {empty ? <text x={W / 2} y={H / 2} font-size="12" fill="currentColor" text-anchor="middle" opacity="0.6">no data in this window</text> : (
        <>
          {band.length > 0 && <polygon points={band.map((p) => x(p.t).toFixed(1) + "," + y(p.hi!).toFixed(1)).concat(band.slice().reverse().map((p) => x(p.t).toFixed(1) + "," + y(p.lo!).toFixed(1))).join(" ")} fill="var(--accent)" fill-opacity="0.2" />}
          {segs.map((s) => <polyline points={s.join(" ")} fill="none" stroke="var(--accent)" stroke-width="1.5" />)}
          <text x={L - 4} y={TP + 9} font-size="11" fill="currentColor" text-anchor="end">{fmtNum(vmax)}</text>
          <text x={L - 4} y={H - B} font-size="11" fill="currentColor" text-anchor="end">{fmtNum(vmin)}</text>
        </>
      )}
      <text x={L} y={H - 5} font-size="11" fill="currentColor">{clock(from, secs)}</text>
      <text x={W - R} y={H - 5} font-size="11" fill="currentColor" text-anchor="end">{clock(to, secs)}</text>
    </svg>
  );
}
