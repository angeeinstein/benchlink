// What an action returned: text, images, JSON; waveforms and other series are also plotted.
import { useEffect, useMemo, useState } from "preact/hooks";
import type { CallResult, ContentItem } from "../api";
import { human, valueText } from "../labels";
import { fmtBytes } from "../download";
import { seriesTable, tableCsv } from "../../../src/csv";

/** A result object as label/value rows (one nested level, e.g. "Out1 · voltage"); null where a table
 *  would not help (not an object, too many entries, deeper nesting): then the JSON is shown. */
export function tableRows(d: unknown): [string, string][] | null {
  if (!d || typeof d !== "object" || Array.isArray(d)) return null;
  const rows: [string, string][] = [];
  const simple = (v: unknown) => v === null || typeof v !== "object" || (Array.isArray(v) && v.length <= 8 && v.every((x) => x === null || typeof x !== "object"));
  for (const [k, v] of Object.entries(d as Record<string, unknown>)) {
    if (simple(v)) rows.push([human(k), valueText(v)]);
    else if (!Array.isArray(v) && Object.values(v as object).every(simple)) for (const [k2, v2] of Object.entries(v as Record<string, unknown>)) rows.push([human(k) + " · " + k2.replace(/_/g, " "), valueText(v2)]);
    else if (Array.isArray(v)) rows.push([human(k), `${v.length} values`]);
    else return null;
  }
  return rows.length && rows.length <= 40 ? rows : null;
}

type Series = { t_s: number[]; v: (number | null)[]; v_lo?: (number | null)[] };
const num = (x: unknown): x is number => typeof x === "number";

function asSeries(d: Record<string, unknown>): Series | null {
  if (Array.isArray(d.t_s) && Array.isArray(d.v) && d.t_s.length === d.v.length) return d as unknown as Series;
  // {t_s, channels: {name: [...]}} (a phone's recording): its first channel
  if (Array.isArray(d.t_s) && d.channels && typeof d.channels === "object") {
    const first = Object.values(d.channels as Record<string, unknown>).find((c) => Array.isArray(c) && c.length === (d.t_s as unknown[]).length);
    if (first) return { t_s: d.t_s as number[], v: first as (number | null)[] };
  }
  if (Array.isArray(d.v) && num(d.t0_s) && num(d.dt_s)) return { t_s: (d.v as unknown[]).map((_, i) => (d.t0_s as number) + i * (d.dt_s as number)), v: d.v as number[] };
  if (Array.isArray(d.v_min) && Array.isArray(d.v_max) && num(d.t0_s) && num(d.bucket_s))
    return { t_s: (d.v_min as unknown[]).map((_, i) => (d.t0_s as number) + (i + 0.5) * (d.bucket_s as number)), v: d.v_max as number[], v_lo: d.v_min as number[] };
  return null;
}
export function findSeries(v: unknown, depth = 0): Series | null {
  if (!v || typeof v !== "object" || depth > 3) return null;
  const s = asSeries(v as Record<string, unknown>);
  if (s && s.v.length > 1) return s;
  for (const x of Object.values(v)) { const r = findSeries(x, depth + 1); if (r) return r; }
  return null;
}

export function SeriesPlot({ s }: { s: Series }) {
  const W = 800, H = 220, P = 34;
  const ts = s.t_s, vs = s.v.map((x) => (x == null ? NaN : x)), lo = s.v_lo?.map((x) => (x == null ? NaN : x));
  let tmin = Infinity, tmax = -Infinity, vmin = Infinity, vmax = -Infinity;
  for (const t of ts) { if (t < tmin) tmin = t; if (t > tmax) tmax = t; }
  for (const x of lo ? vs.concat(lo) : vs) if (isFinite(x)) { if (x < vmin) vmin = x; if (x > vmax) vmax = x; }
  if (vmin === vmax) { vmin -= 1; vmax += 1; }
  const x = (t: number) => P + ((t - tmin) / (tmax - tmin || 1)) * (W - 2 * P);
  const y = (v: number) => H - P - ((v - vmin) / (vmax - vmin)) * (H - 2 * P);
  const pts = ts.map((t, i) => (isFinite(vs[i]) ? x(t).toFixed(1) + "," + y(vs[i]).toFixed(1) : "")).filter(Boolean);
  const loPts = lo ? ts.map((t, i) => (isFinite(lo[i]) ? x(t).toFixed(1) + "," + y(lo[i]).toFixed(1) : "")).filter(Boolean) : [];
  const f = (n: number) => String(Number(n.toPrecision(3)));
  return (
    <svg class="plot" viewBox={`0 0 ${W} ${H}`} role="img" aria-label="plot">
      <line x1={P} y1={H - P} x2={W - P} y2={H - P} stroke="currentColor" stroke-opacity="0.3" />
      <line x1={P} y1={P} x2={P} y2={H - P} stroke="currentColor" stroke-opacity="0.3" />
      {lo && <polygon points={pts.join(" ") + " " + loPts.slice().reverse().join(" ")} fill="var(--accent)" fill-opacity="0.25" />}
      <polyline points={pts.join(" ")} fill="none" stroke="var(--accent)" stroke-width="1.4" />
      <text x="2" y={P + 4} font-size="11" fill="currentColor">{f(vmax)}</text>
      <text x="2" y={H - P} font-size="11" fill="currentColor">{f(vmin)}</text>
      <text x={P} y={H - 8} font-size="11" fill="currentColor">{f(tmin)} s</text>
      <text x={W - P} y={H - 8} font-size="11" fill="currentColor" text-anchor="end">{f(tmax)} s</text>
    </svg>
  );
}

/** An image that opens full screen when tapped; where the browser cannot (e.g. iPhone Safari) it
 *  opens in a page-filling viewer instead, where it can be pinch-zoomed. */
export function Zoomable({ src, alt }: { src: string; alt: string }) {
  const [overlay, setOverlay] = useState(false);
  useEffect(() => {
    if (!overlay) return;
    const key = (e: KeyboardEvent) => { if (e.key === "Escape") setOverlay(false); };
    document.addEventListener("keydown", key);
    return () => document.removeEventListener("keydown", key);
  }, [overlay]);
  function open(e: MouseEvent) {
    const el = e.currentTarget as HTMLImageElement;
    if (typeof el.requestFullscreen === "function") el.requestFullscreen().catch(() => setOverlay(true));
    else setOverlay(true);
  }
  return (
    <>
      <img class="zoom" src={src} alt={alt} onClick={open} />
      {overlay && (
        <div class="viewer" role="dialog" aria-label={alt} onClick={() => setOverlay(false)}>
          <img src={src} alt={alt} />
          <button type="button" class="close" aria-label="Close" onClick={() => setOverlay(false)}>✕</button>
        </div>
      )}
    </>
  );
}

/** A file that a device returned: its name, size and a button that saves it. */
function FileItem({ c }: { c: ContentItem }) {
  const bytes = useMemo(() => { try { return Uint8Array.from(atob(String(c.data)), (x) => x.charCodeAt(0)); } catch { return null; } }, [c.data]);
  if (!bytes) return <div class="bad">The file {c.name} did not arrive completely.</div>;
  return (
    <div class="row file" data-file={c.name}>
      <span class="mono">{c.name}</span> <span class="mut small">{fmtBytes(bytes.length)}</span>
      <button type="button" class="small" onClick={() => download(bytes, c.name ?? "file", c.mime_type ?? "application/octet-stream")}>Download</button>
    </div>
  );
}

/** Saves text or bytes as a file (a CSV of a result). */
function download(text: string | Uint8Array<ArrayBuffer>, name: string, type: string) {
  const url = URL.createObjectURL(new Blob([text], { type }));
  const a = document.createElement("a");
  a.href = url; a.download = name;
  document.body.append(a); a.click(); a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 10_000);
}

/** Download CSV for a result with a series (built once per result, not on every render). */
function CsvButton({ data }: { data: unknown }) {
  const table = useMemo(() => seriesTable(data), [data]);
  if (!table) return null;
  return <button type="button" class="small" data-csv onClick={() => download(tableCsv(table), "benchlink-data.csv", "text/csv")}>Download CSV <span class="mut">({table.rows.length} rows)</span></button>;
}

export function ContentItems({ items }: { items: ContentItem[] }) {
  return (
    <>
      {items.map((c) => {
        if (c.type === "text") return <pre class="mono">{c.text}</pre>;
        if (c.type === "image") return <Zoomable src={`data:${c.mime_type};base64,${c.data}`} alt="image from the device" />;
        if (c.type === "audio") return <audio class="rec" controls preload="metadata" src={`data:${c.mime_type};base64,${c.data}`} data-audio />;
        if (c.type === "file") return <FileItem c={c} />;
        const series = findSeries(c.data);
        const txt = JSON.stringify(c.data, null, 2);
        const rows = tableRows(c.data);
        return (
          <>
            {series && <SeriesPlot s={series} />}
            <CsvButton data={c.data} />
            {rows ? (
              <>
                <table class="kv"><tbody>{rows.map(([k, v]) => <tr><th>{k}</th><td>{v}</td></tr>)}</tbody></table>
                <details><summary class="mut small">Raw data</summary><pre class="mono">{txt}</pre></details>
              </>
            ) : txt.length > 1500 ? <details><summary class="mut">Data ({txt.length} characters)</summary><pre class="mono">{txt}</pre></details> : <pre class="mono">{txt}</pre>}
          </>
        );
      })}
    </>
  );
}

export function Result({ res }: { res: CallResult }) {
  return (
    <div class="result">
      {res.ok === false && <div class="bad">Error: {res.error ?? "unknown error"}</div>}
      <ContentItems items={res.content ?? []} />
    </div>
  );
}
