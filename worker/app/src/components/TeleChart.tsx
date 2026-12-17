// One telemetry channel over a time window: a line, and for long windows the min/max band.
import { fmtNum } from "../util";
import { gapFor, runs } from "./runs";

export interface Pt { t: number; v: number | null; lo?: number | null; hi?: number | null }

const clock = (ms: number, secs: boolean) => new Date(ms).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: secs ? "2-digit" : undefined });

export function TeleChart({ title, pts, from: windowFrom, to, onOff = false }: { title: string; pts: Pt[]; from: number; to: number; onOff?: boolean }) {
  const W = 400, H = 160, L = 46, R = 8, TP = 22, B = 20;
  // data newer than the window's start (e.g. a device that connected a minute ago): the chart
  // starts at the first sample instead of squeezing it against the right edge
  const first = pts.find((p) => p.v != null || p.lo != null)?.t;
  const from = first != null && first > windowFrom ? Math.max(windowFrom, first - (to - first) * 0.03) : windowFrom;
  let vmin = Infinity, vmax = -Infinity;
  for (const p of pts) for (const x of [p.v, p.lo, p.hi]) if (x != null && isFinite(x)) { if (x < vmin) vmin = x; if (x > vmax) vmax = x; }
  const empty = vmin === Infinity;
  if (onOff) { vmin = -0.15; vmax = 1.15; }
  else {
    if (!empty && vmin === vmax) { const d = Math.abs(vmin) * 0.05 || 1; vmin -= d; vmax += d; }
    if (!empty) { const pad = (vmax - vmin) * 0.08; vmin -= pad; vmax += pad; }
  }
  const x = (t: number) => L + ((t - from) / (to - from || 1)) * (W - L - R);
  const y = (v: number) => H - B - ((v - vmin) / (vmax - vmin)) * (H - B - TP);
  // a gap longer than 30 s (or 1/200 of the window) breaks the line
  // (of the selected window, not of the cropped range: its buckets are as wide as the window says)
  const gap = gapFor(windowFrom, to);
  const fin = (v: number | null | undefined): v is number => v != null && isFinite(v);
  // on/off channels are drawn as steps: the state holds until the next sample
  const segs = runs(pts, (p) => fin(p.v), gap).map((r) => r.flatMap((p, i) => {
    const here = x(p.t).toFixed(1) + "," + y(p.v!).toFixed(1);
    return onOff && i > 0 ? [x(p.t).toFixed(1) + "," + y(r[i - 1].v!).toFixed(1), here] : [here];
  }));
  // the min/max band breaks at the same places: missing buckets and long gaps
  const bands = runs(pts, (p) => fin(p.lo) && fin(p.hi), gap);
  const bandPoints = (b: Pt[]) => b.map((p) => x(p.t).toFixed(1) + "," + y(p.hi!).toFixed(1)).concat(b.slice().reverse().map((p) => x(p.t).toFixed(1) + "," + y(p.lo!).toFixed(1))).join(" ");
  const secs = to - from <= 3600_000;
  return (
    <svg class="tplot" viewBox={`0 0 ${W} ${H}`} role="img" aria-label={title}>
      <text x={L} y="15" font-size="13" fill="currentColor" font-weight="600">{title}</text>
      <rect x={L} y={TP} width={W - L - R} height={H - B - TP} fill="none" stroke="currentColor" stroke-opacity="0.2" />
      {empty ? <text x={W / 2} y={H / 2} font-size="12" fill="currentColor" text-anchor="middle" opacity="0.6">no data in this window</text> : (
        <>
          {bands.map((b) => <polygon class="band" points={bandPoints(b)} fill="var(--accent)" fill-opacity="0.2" />)}
          {segs.map((s) => <polyline points={s.join(" ")} fill="none" stroke="var(--accent)" stroke-width="1.5" />)}
          <text x={L - 4} y={TP + 9} font-size="11" fill="currentColor" text-anchor="end">{onOff ? "ON" : fmtNum(vmax)}</text>
          <text x={L - 4} y={H - B} font-size="11" fill="currentColor" text-anchor="end">{onOff ? "OFF" : fmtNum(vmin)}</text>
        </>
      )}
      <text x={L} y={H - 5} font-size="11" fill="currentColor">{clock(from, secs)}</text>
      <text x={W - R} y={H - 5} font-size="11" fill="currentColor" text-anchor="end">{clock(to, secs)}</text>
    </svg>
  );
}
