// CSV exports (comma separated, "." decimals, one header row; opens in spreadsheets and scripts).
// Used by the hub for telemetry and by the dashboard for series in results (recordings, waveforms).

/** One CSV field: quoted where needed. Numbers keep full precision; null and non-finite are empty. */
export function csvField(v: unknown): string {
  if (v === null || v === undefined) return "";
  if (typeof v === "number") return Number.isFinite(v) ? String(v) : "";
  if (typeof v === "boolean") return v ? "1" : "0";
  const s = typeof v === "string" ? v : JSON.stringify(v);
  return /[",\r\n]/.test(s) || /^\s|\s$/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s;
}

export function csvRow(fields: unknown[]): string {
  return fields.map(csvField).join(",") + "\r\n";
}

/** The header of a telemetry CSV: time (ISO), unix_ms, one column per channel. */
export function telemetryCsvHeader(channels: string[]): string {
  return csvRow(["time", "unix_ms", ...channels]);
}

/** Telemetry samples (t: Unix ms) as rows, one column per channel in the given order (no header). */
export function telemetryCsvRows(samples: { t: number; v: Record<string, number | null> }[], channels: string[]): string {
  let out = "";
  for (const s of samples) out += csvRow([new Date(s.t).toISOString(), s.t, ...channels.map((n) => s.v[n] ?? null)]);
  return out;
}

/** Header and rows in one string (small exports and tests). */
export function telemetryCsv(samples: { t: number; v: Record<string, number | null> }[], channels?: string[]): string {
  const names = channels?.length ? channels : [...new Set(samples.flatMap((s) => Object.keys(s.v)))];
  return telemetryCsvHeader(names) + telemetryCsvRows(samples, names);
}

const isNumArray = (a: unknown): a is (number | null)[] => Array.isArray(a) && a.every((x) => x === null || typeof x === "number");
const num = (x: unknown): x is number => typeof x === "number" && Number.isFinite(x);

/**
 * The table in an action's JSON result, if it has one: a time column (t_s, or from t0_s/dt_s,
 * t0_s/bucket_s or frame_s) and every number list of the same length, also those in `channels`
 * (a sensors recording) and one level down (a scope's `decimated`). Null: nothing to export.
 */
export function seriesTable(data: unknown, depth = 0): { columns: string[]; rows: (number | null)[][] } | null {
  if (!data || typeof data !== "object" || Array.isArray(data) || depth > 2) return null;
  const d = data as Record<string, unknown>;
  const lists: [string, (number | null)[]][] = [];
  for (const [k, v] of Object.entries(d)) if (k !== "t_s" && isNumArray(v) && v.length > 1) lists.push([k, v]);
  if (d.channels && typeof d.channels === "object" && !Array.isArray(d.channels)) {
    for (const [k, v] of Object.entries(d.channels as Record<string, unknown>)) if (isNumArray(v) && v.length > 1) lists.push([k, v]);
  }
  const n = isNumArray(d.t_s) ? d.t_s.length : lists.length ? Math.max(...lists.map(([, v]) => v.length)) : 0;
  let t: (number | null)[] | null = isNumArray(d.t_s) ? d.t_s : null;
  if (!t && n > 1) {
    if (num(d.t0_s) && num(d.dt_s)) t = Array.from({ length: n }, (_, i) => (d.t0_s as number) + i * (d.dt_s as number));
    else if (num(d.t0_s) && num(d.bucket_s)) t = Array.from({ length: n }, (_, i) => (d.t0_s as number) + (i + 0.5) * (d.bucket_s as number));
    else if (num(d.frame_s)) t = Array.from({ length: n }, (_, i) => Math.round(i * (d.frame_s as number) * 1e6) / 1e6);
  }
  const cols = lists.filter(([, v]) => v.length === n);
  if (t && cols.length) return { columns: ["t_s", ...cols.map(([k]) => k)], rows: t.map((x, i) => [x, ...cols.map(([, v]) => v[i])]) };
  for (const v of Object.values(d)) {
    const inner = v && typeof v === "object" && !Array.isArray(v) ? seriesTable(v, depth + 1) : null;
    if (inner) return inner;
  }
  return null;
}

export function tableCsv(t: { columns: string[]; rows: unknown[][] }): string {
  return csvRow(t.columns) + t.rows.map(csvRow).join("");
}
