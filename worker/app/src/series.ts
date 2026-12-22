// A device's telemetry as points for the charts. Free of browser and JSX code for the Worker's unit tests.
import type { TelemetryResult } from "./api";

export const MAX_POINTS = 600;
/** One point: a sample, or a bucket's mean with its minimum and maximum. */
export interface Pt { t: number; v: number | null; lo?: number | null; hi?: number | null }
export type Series = Record<string, Pt[]>;

/** An answer of the telemetry API as points: raw samples, or per bucket its mean with min and max. */
export function toSeries(data: TelemetryResult): Series {
  const from = Date.parse(data.from), out: Series = {};
  for (const [name, s] of Object.entries(data.channels)) {
    if (s.t_s && s.v) out[name] = s.t_s.map((t, i) => ({ t: from + t * 1000, v: s.v![i] }));
    else if (s.v_mean && s.t0_s != null && s.bucket_s) out[name] = s.v_mean.map((v, i) => ({ t: from + (s.t0_s! + (i + 0.5) * s.bucket_s!) * 1000, v, lo: s.v_min?.[i], hi: s.v_max?.[i] }));
  }
  return out;
}

/** The series with one live sample added and what left the window dropped. */
export function addSample(series: Series, t: number, values: Record<string, number | null>, windowMs: number): Series {
  const out: Series = { ...series };
  for (const [name, v] of Object.entries(values)) {
    const pts = out[name] ?? [], last = pts[pts.length - 1];
    if (last && t <= last.t) continue;
    // closer than the window's resolution: only a change is worth a point (a switch, a step)
    if (last && t - last.t < windowMs / MAX_POINTS && v === last.v) continue;
    const start = pts.findIndex((p) => p.t >= t - windowMs);
    out[name] = [...(start > 0 ? pts.slice(start) : start < 0 ? [] : pts), { t, v }];
  }
  return out;
}
