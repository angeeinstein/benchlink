// A phone's picture series (trait series/1, docs/SERIES.md): start one, look at it as contact sheets,
// open single pictures, download all of them. The pictures stay on the phone until then.
import { useEffect, useRef, useState } from "preact/hooks";
import { api, type ActionSpec, type CallResult } from "../api";
import { ByHand, handArgs, handTimeout, type Hand } from "../components/ByHand";
import { Zoomable } from "../components/Content";
import { download, fmtBytes, fmtDuration } from "../download";
import { ago, every } from "../util";
import { seriesZip } from "../zip";

/** The actions this card offers: they are not repeated under Actions. */
export const SERIES_ACTIONS = new Set(["series_start", "clip_record", "long_exposure", "series_stop", "series_list", "series_info", "series_sheet", "series_picture", "series_keep", "series_delete", "series_read"]);

interface OneSeries { series: string; name: string; started: string; state: string; duration_s: number; ended_by?: string; every_s: number; on_change: boolean; video?: boolean; fps?: number; long?: { seconds: number; combine: string; frames?: number; light_s?: number }; kept?: boolean; pictures: number; bytes: number }
interface Listing { running: string | null; series: OneSeries[]; bytes: number; bytes_limit: number }
interface Sheet { width: number; height: number; columns: number; cell_width: number; cell_height: number; pictures: number; shown: { n: number; t_s: number }[] }
interface Crop { x: number; y: number; w: number; h: number }

const POLL_MS = 15_000, PAGE = 20;
const json = <T,>(r: CallResult) => (r.content?.find((c) => c.type === "json") as { data: T } | undefined)?.data;
const image = (r: CallResult) => { const i = r.content?.find((c) => c.type === "image") as { mime_type: string; data: string } | undefined; return i && `data:${i.mime_type};base64,${i.data}`; };
const how = (s: OneSeries) => (s.long ? `${fmtDuration(s.long.light_s ?? 0)} of ${fmtDuration(s.long.seconds)} of light` : s.on_change ? "when it changes" : `every ${s.every_s} s`);
const count = (n: number) => `${n} picture${n === 1 ? "" : "s"}`;
/** A picture's time: the frames of a video are only some ms apart. */
const when = (s: OneSeries, t: number) => (s.video ? `${(t * 1000).toFixed(1)} ms` : fmtDuration(t));

export function Series({ id, actions, online, readOnly }: { id: string; actions: ActionSpec[]; online: boolean; readOnly: boolean }) {
  const [list, setList] = useState<Listing | null>(null);
  const [msg, setMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const [busy, setBusy] = useState("");
  const [name, setName] = useState("");
  const [secs, setSecs] = useState("10");
  const [change, setChange] = useState(false);
  const [light, setLight] = useState(false);
  const [crop, setCrop] = useState<Crop | null>(null);
  const [hand, setHand] = useState<Hand>({});
  const [aim, setAim] = useState<string | null>(null);
  const [open, setOpen] = useState<string | null>(null);
  const seen = useRef(0);
  const current = useRef(id);
  current.current = id;
  const props = actions.find((a) => a.name === "series_start")?.input_schema?.properties ?? {};
  const film = actions.find((a) => a.name === "clip_record")?.input_schema?.properties;
  const long = actions.find((a) => a.name === "long_exposure")?.input_schema?.properties;
  const off = readOnly ? "The device is read-only" : !online ? "The device is offline" : "";

  /** [quiet]: a look in the background says nothing when it fails. */
  async function load(quiet = false) {
    const r = await api.call(id, "series_list", {}, { history: false });
    if (current.current !== id) return;
    const l = json<Listing>(r);
    if (r.ok && l) { setList(l); seen.current = Date.now(); } else if (!quiet) setMsg({ ok: false, text: r.error ?? "no answer" });
  }
  useEffect(() => { setList(null); setOpen(null); setMsg(null); setCrop(null); setAim(null); setHand({}); }, [id]);
  useEffect(() => { if (online) load(); }, [id, online]);
  const running = list?.series.find((s) => s.series === list.running), runs = !!running;
  // it goes on, ends or begins elsewhere: looked at now and then while one runs, else when the page shows again
  useEffect(() => {
    if (!online) return;
    if (runs) return every(POLL_MS, () => { if (Date.now() - seen.current > POLL_MS / 2) load(true); });
    const v = () => { if (document.visibilityState === "visible") load(true); };
    document.addEventListener("visibilitychange", v);
    return () => document.removeEventListener("visibilitychange", v);
  }, [id, online, runs]);

  async function act(action: string, args: Record<string, unknown>, done: string): Promise<CallResult> {
    setBusy(action); setMsg(null);
    const r = await api.call(id, action, args, { history: false, timeoutMs: action === "clip_record" ? 60_000 + 2000 * Number(args.seconds) : action === "series_start" || action === "long_exposure" ? Math.max(60_000, handTimeout(hand, props) ?? 0) : undefined });
    setBusy("");
    setMsg(r.ok ? (done ? { ok: true, text: done } : null) : { ok: false, text: r.error ?? "error" });
    if (r.ok || !r.auth) await load();
    return r;
  }

  async function choose() {
    setBusy("aim"); setMsg(null);
    const r = await api.call(id, "capture", { ...(light ? { light: true } : {}), ...handArgs(hand, props) }, { history: false, timeoutMs: handTimeout(hand, props) });
    setBusy("");
    const src = r.ok ? image(r) : undefined;
    if (current.current !== id) return;
    if (src) setAim(src); else setMsg({ ok: false, text: r.error ?? "no picture" });
  }

  const least = Number((props.every_s as { minimum?: number } | undefined)?.minimum ?? 1);
  return (
    <section class="card" id="series" data-series-card>
      <h2>Picture series{film ? " and video clips" : ""}</h2>
      <p class="mut small" style="margin-top:-6px">The phone takes pictures by itself for hours, e.g. of a display, also with its screen off. They stay on the phone until you download them.</p>
      {running ? (
        <div class="sesrun" data-running={running.series}>
          <div><b class="bad">● {running.long ? "Long exposure" : "Taking pictures"}</b> {running.name || (running.long ? "" : "series")} <span class="mut">· {how(running)} · {count(running.pictures)}</span></div>
          <div class="row"><button type="button" disabled={!!busy || !!off} title={off} onClick={() => act("series_stop", {}, "")}>{busy === "series_stop" ? "Stopping…" : "Stop"}</button></div>
        </div>
      ) : (
        <form class="sesnew" onSubmit={async (e) => {
          e.preventDefault();
          const args: Record<string, unknown> = { every_s: Number(secs), ...handArgs(hand, props) };
          if (change) args.on_change = true;
          if (light) args.light = true;
          if (crop) args.crop = crop;
          if (name.trim()) args.name = name.trim();
          const r = await act("series_start", args, "");
          if (r.ok) { setName(""); setAim(null); setOpen(json<OneSeries>(r)?.series ?? null); }
        }}>
          <div class="row">
            {!!props.on_change && (
              <select aria-label="When to take a picture" value={change ? "change" : "time"} onChange={(e) => { const c = (e.target as HTMLSelectElement).value === "change"; setChange(c); setSecs(c ? "1" : "10"); }}>
                <option value="time">Regularly</option><option value="change">When it changes</option>
              </select>
            )}
            <label class="row" style="gap:4px">{change ? "at most every" : "every"} <input type="number" aria-label="Seconds between pictures" min={least} max={3600} step="any" required value={secs} onInput={(e) => setSecs((e.target as HTMLInputElement).value)} style="width:80px" /> s</label>
            {!!props.light && <label class="row" style="gap:4px"><input type="checkbox" name="light" checked={light} onChange={(e) => setLight((e.target as HTMLInputElement).checked)} />Light</label>}
          </div>
          {!!props.crop && (
            <div class="row">
              <button type="button" disabled={!!busy || !!off} title={off} onClick={choose}>{busy === "aim" ? "Taking a picture…" : crop ? "Change the area" : "Choose the area"}</button>
              <span class="mut small" data-crop>{crop ? `${Math.round(crop.w * 100)} × ${Math.round(crop.h * 100)} % of the picture` : "the whole picture"}</span>
              {crop && <button type="button" class="link" onClick={() => setCrop(null)}>Whole picture</button>}
            </div>
          )}
          {aim && <Area src={aim} crop={crop} onCrop={setCrop} onClose={() => setAim(null)} />}
          {change && !crop && !!props.crop && <p class="mut small">Choose the area of the display: otherwise anything that moves in the picture counts as a change.</p>}
          <ByHand props={props} value={hand} onChange={setHand} />
          <div class="row">
            <input type="text" aria-label="Name of the series" placeholder="name (optional)" maxLength={200} value={name} onInput={(e) => setName((e.target as HTMLInputElement).value)} style="flex:1 1 140px;min-width:0" />
            <button type="submit" class="primary" disabled={!!busy || !!off} title={off}>{busy === "series_start" ? "Starting…" : "Start"}</button>
          </div>
        </form>
      )}
      {long && !running && <Long props={long} busy={busy} off={off} onStart={async (args) => { const r = await act("long_exposure", args, ""); if (r.ok) setOpen(json<OneSeries>(r)?.series ?? null); return r.ok; }} />}
      {film && !running && <Film props={film} busy={busy} off={off} onFilm={async (args) => { const r = await act("clip_record", args, ""); if (r.ok) setOpen(json<OneSeries>(r)?.series ?? null); return r.ok; }} />}
      {msg && <p class={"small " + (msg.ok ? "ok" : "bad")} role="status">{msg.text}</p>}
      {!online && !list && <p class="mut">The device is offline: its series show once it is back.</p>}
      {list && !list.series.length && <p class="mut">No picture series yet.</p>}
      {list?.series.map((s) => (
        <details class="group ses" key={s.series} data-series={s.series} open={open === s.series} onToggle={(e) => { const o = (e.target as HTMLDetailsElement).open; if (o) setOpen(s.series); else if (open === s.series) setOpen(null); }}>
          <summary>{s.name || (s.video ? "Video" : s.long ? "Long exposure" : "Series")} <span class="mut">· {s.video ? `${s.duration_s.toFixed(1)} s at ${Math.round(s.fps ?? 0)} fps` : s.long ? `${fmtDuration(s.long.light_s ?? 0)} of light${s.long.combine === "brightest" ? ", brightest points" : ""}` : `${count(s.pictures)} · ${fmtDuration(s.duration_s)}`} · {fmtBytes(s.bytes)} · <span title={new Date(s.started).toLocaleString()}>{ago(s.started)}</span>{s.kept ? " · kept" : ""}</span></summary>
          {open === s.series && <Look id={id} s={s} running={s === running} online={online} off={off} busy={!!busy} onKeep={() => act("series_keep", { series: s.series, keep: !s.kept }, "")}
            onDelete={() => { if (confirm(s.video ? `Delete the video “${s.name || s.series}” from the phone?` : `Delete the picture series “${s.name || s.series}” with all its pictures from the phone?`)) act("series_delete", { series: s.series }, "Deleted"); }} />}
        </details>
      ))}
      {list && list.series.length > 0 && <p class="mut small">{fmtBytes(list.bytes)} of {fmtBytes(list.bytes_limit)} used on the phone. When it is full, the oldest go first, except kept ones. <button type="button" class="link" disabled={!online || !!busy} onClick={() => load()}>Refresh</button></p>}
    </section>
  );
}

/** Light collected for seconds to hours: stars, light trails, something very faint. */
function Long({ props, busy, off, onStart }: { props: NonNullable<ActionSpec["input_schema"]>["properties"] & {}; busy: string; off: string; onStart: (args: Record<string, unknown>) => Promise<boolean> }) {
  const [time, setTime] = useState("30");
  const [unit, setUnit] = useState("1");
  const [combine, setCombine] = useState("sum");
  const [far, setFar] = useState(false);
  const [name, setName] = useState("");
  const most = (props.seconds as { maximum?: number } | undefined)?.maximum ?? 43200;
  return (
    <form class="sesnew" data-long onSubmit={async (e) => {
      e.preventDefault();
      const seconds = Number(time) * Number(unit);
      if (seconds > 60 && !confirm(`Collect light for ${fmtDuration(seconds)}? The camera is not free for anything else until then. Leave the phone standing still, best with a charger.`)) return;
      if (await onStart({ seconds, combine, ...(seconds > 60 ? { confirm_seconds: seconds } : {}), ...(far && props.focus_m ? { focus_m: 100 } : {}), ...(name.trim() ? { name: name.trim() } : {}) })) setName("");
    }}>
      <div class="row">
        <b>Long exposure</b>
        <input type="number" aria-label="Length of the long exposure" min={1 / Number(unit)} max={most / Number(unit)} step="any" required value={time} onInput={(e) => setTime((e.target as HTMLInputElement).value)} style="width:70px" />
        <select aria-label="Unit of the length" value={unit} onChange={(e) => setUnit((e.target as HTMLSelectElement).value)}><option value="1">s</option><option value="60">min</option><option value="3600">h</option></select>
        <select aria-label="How the light is put together" value={combine} onChange={(e) => setCombine((e.target as HTMLSelectElement).value)}><option value="sum">add up all light</option><option value="brightest">keep the brightest (trails)</option></select>
        {!!props.focus_m && <label class="row" style="gap:4px"><input type="checkbox" name="far" checked={far} onChange={(e) => setFar((e.target as HTMLInputElement).checked)} />Focus far away</label>}
      </div>
      <div class="row">
        <input type="text" aria-label="Name of the long exposure" placeholder="name (optional)" maxLength={200} value={name} onInput={(e) => setName((e.target as HTMLInputElement).value)} style="flex:1 1 140px;min-width:0" />
        <button type="submit" disabled={!!busy || !!off} title={off}>{busy === "long_exposure" ? "Starting…" : "Expose"}</button>
      </div>
    </form>
  );
}

/** A short video as fast as the camera can, looked at frame by frame. */
function Film({ props, busy, off, onFilm }: { props: NonNullable<ActionSpec["input_schema"]>["properties"] & {}; busy: string; off: string; onFilm: (args: Record<string, unknown>) => Promise<boolean> }) {
  const rates = [...((props.fps?.enum as number[] | undefined) ?? [])].sort((a, b) => b - a);
  const [fps, setFps] = useState("");
  const [secs, setSecs] = useState("2");
  const [light, setLight] = useState(false);
  const [name, setName] = useState("");
  return (
    <form class="sesnew" data-film onSubmit={async (e) => {
      e.preventDefault();
      if (await onFilm({ seconds: Number(secs), ...(fps ? { fps: Number(fps) } : {}), ...(light ? { light: true } : {}), ...(name.trim() ? { name: name.trim() } : {}) })) setName("");
    }}>
      <div class="row">
        <b>Video</b>
        <select aria-label="Frames per second" value={fps} onChange={(e) => setFps((e.target as HTMLSelectElement).value)}><option value="">fastest</option>{rates.map((r) => <option value={String(r)}>{r} fps</option>)}</select>
        <label class="row" style="gap:4px"><input type="number" aria-label="Seconds of video" min={0.1} max={(props.seconds as { maximum?: number } | undefined)?.maximum ?? 30} step="any" required value={secs} onInput={(e) => setSecs((e.target as HTMLInputElement).value)} style="width:70px" /> s</label>
        {!!props.light && <label class="row" style="gap:4px"><input type="checkbox" name="film-light" checked={light} onChange={(e) => setLight((e.target as HTMLInputElement).checked)} />Light</label>}
      </div>
      <div class="row">
        <input type="text" aria-label="Name of the video" placeholder="name (optional)" maxLength={200} value={name} onInput={(e) => setName((e.target as HTMLInputElement).value)} style="flex:1 1 140px;min-width:0" />
        <button type="submit" disabled={!!busy || !!off} title={off}>{busy === "clip_record" ? "Filming…" : "Film"}</button>
      </div>
    </form>
  );
}

/** A picture of what the camera sees: a rectangle drawn on it is the area to take. */
function Area({ src, crop, onCrop, onClose }: { src: string; crop: Crop | null; onCrop: (c: Crop | null) => void; onClose: () => void }) {
  const from = useRef<{ x: number; y: number } | null>(null);
  const at = (e: PointerEvent) => {
    const b = (e.currentTarget as HTMLElement).getBoundingClientRect(), f = (v: number) => Math.min(1, Math.max(0, v));
    return { x: f((e.clientX - b.left) / b.width), y: f((e.clientY - b.top) / b.height) };
  };
  const r = (v: number) => Math.round(v * 1000) / 1000;
  function move(e: PointerEvent) {
    const a = from.current;
    if (!a) return;
    const p = at(e), x = r(Math.min(a.x, p.x)), y = r(Math.min(a.y, p.y)), w = r(Math.abs(a.x - p.x)), h = r(Math.abs(a.y - p.y));
    // a tap is no area
    if (w >= 0.03 && h >= 0.03) onCrop({ x, y, w: Math.min(w, r(1 - x)), h: Math.min(h, r(1 - y)) });
  }
  return (
    <div>
      <p class="small mut">Draw a rectangle around the display.</p>
      <div class="aim" data-aim onPointerDown={(e) => { from.current = at(e); (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId); }} onPointerMove={move} onPointerUp={(e) => { move(e); from.current = null; }} onPointerCancel={() => { from.current = null; }}>
        <img src={src} alt="What the camera sees now" draggable={false} />
        {crop && <span class="aimbox" style={{ left: `${crop.x * 100}%`, top: `${crop.y * 100}%`, width: `${crop.w * 100}%`, height: `${crop.h * 100}%` }} />}
      </div>
      <button type="button" onClick={onClose}>Done</button>
    </div>
  );
}

/** One series: its contact sheets, single pictures, the download. */
function Look({ id, s, running, online, off, busy, onKeep, onDelete }: { id: string; s: OneSeries; running: boolean; online: boolean; off: string; busy: boolean; onKeep: () => void; onDelete: () => void }) {
  /** null: an overview of the whole series; else the page of 20 pictures. */
  const [page, setPage] = useState<number | null>(null);
  const [sheet, setSheet] = useState<{ src: string; m: Sheet } | null>(null);
  const [one, setOne] = useState<{ n: number; t: number; src: string } | null>(null);
  const [err, setErr] = useState("");
  const [wait, setWait] = useState(false);
  const [job, setJob] = useState<{ done: number; size: number } | null>(null);
  const abort = useRef<AbortController | null>(null);
  const gone = useRef(false);
  useEffect(() => { gone.current = false; return () => { gone.current = true; abort.current?.abort(); }; }, []);
  const pages = Math.ceil(s.pictures / PAGE);
  // of a running series the sheet with its newest pictures is fetched again as they come
  const fresh = running && (page === null || page === pages - 1) ? s.pictures : 0;
  useEffect(() => {
    let old = false;
    setErr(""); setWait(true);
    const range = page === null ? {} : { from_n: page * PAGE + 1, to_n: (page + 1) * PAGE };
    api.call(id, "series_sheet", { series: s.series, count: PAGE, ...range }, { history: false }).then((r) => {
      if (old) return;
      setWait(false);
      const src = image(r), m = json<Sheet>(r);
      if (r.ok && src && m) setSheet({ src, m }); else setErr(r.error ?? "no answer");
    });
    return () => { old = true; };
  }, [id, s.series, page, fresh]);

  async function show(n: number) {
    setErr("");
    const r = await api.call(id, "series_picture", { series: s.series, n }, { history: false });
    if (gone.current) return;
    const src = image(r), m = json<{ n: number; t_s: number }>(r);
    if (r.ok && src && m) setOne({ n: m.n, t: m.t_s, src }); else setErr(r.error ?? "no answer");
  }

  // of a long exposure the newest picture is what counts, until somebody looks at another one or closes it
  const newest = s.long ? s.pictures : 0;
  const follow = useRef(true);
  useEffect(() => { if (newest && follow.current) show(newest); }, [id, s.series, newest]);
  const pick = (n: number) => { follow.current = n === s.pictures; show(n); };

  async function get() {
    const ctl = (abort.current = new AbortController());
    setErr(""); setJob({ done: 0, size: s.bytes });
    const file = (name: string, progress: (d: number, n: number) => void) => download((offset, length) => api.call(id, "series_read", { series: s.series, file: name, offset, length }, { history: false }), ctl.signal, progress);
    const bytes = (done: number, size: number) => setJob({ done, size });
    try {
      let blob = s.video ? await file("video.mp4", bytes) : null;
      if (!s.video) {
        const csv = await file("pictures.csv", () => {});
        const pics = csv && (await file("pictures.mjpeg", bytes));
        if (csv && pics) blob = await seriesZip(csv, pics, s.started);
      }
      if (!blob) return;
      if (ctl.signal.aborted) return;
      const a = document.createElement("a");
      a.href = URL.createObjectURL(blob);
      a.download = `${s.series}.${s.video ? "mp4" : "zip"}`;
      a.click();
      setTimeout(() => URL.revokeObjectURL(a.href), 60_000);
    } catch (e) {
      setErr(`Download: ${(e as Error).message}`);
    } finally { if (abort.current === ctl) setJob(null); }
  }

  const m = sheet?.m;
  return (
    <div class="sesfiles">
      {s.ended_by && s.ended_by !== "stopped" && <p class="mut small">Ended: {s.ended_by === "max_hours" ? "its time was up" : s.ended_by === "max_pictures" ? "it has all its pictures" : s.ended_by === "complete" ? "all its light is collected; the last picture is the result" : s.ended_by}</p>}
      {pages > 1 && (
        <div class="row" data-pages>
          <button type="button" aria-pressed={page === null} disabled={!online} onClick={() => setPage(null)}>Overview</button>
          <button type="button" aria-label="Earlier pictures" disabled={!online || !page} onClick={() => setPage(page! - 1)}>‹</button>
          <span class="mut small">{page === null ? `${PAGE} of ${s.pictures}` : `${page * PAGE + 1}–${Math.min(s.pictures, (page + 1) * PAGE)} of ${s.pictures}`}</span>
          <button type="button" aria-label="Later pictures" disabled={!online || (page ?? -1) >= pages - 1} onClick={() => setPage(page === null ? 0 : page + 1)}>›</button>
        </div>
      )}
      {!sheet && !err && <p class="mut">Loading…</p>}
      {sheet && m && (
        <div class="sheet" data-sheet style={{ opacity: wait ? 0.6 : 1 }}>
          <img src={sheet.src} alt={`Contact sheet with ${count(m.shown.length)}`} width={m.width} height={m.height} />
          {m.shown.map((p, i) => (
            <button type="button" aria-label={`Picture ${p.n}, ${when(s, p.t_s)}`} title={`Picture ${p.n}, ${when(s, p.t_s)}`} disabled={!online} onClick={() => pick(p.n)}
              style={{ left: `${((i % m.columns) * m.cell_width * 100) / m.width}%`, top: `${(Math.floor(i / m.columns) * m.cell_height * 100) / m.height}%`, width: `${(m.cell_width * 100) / m.width}%`, height: `${(m.cell_height * 100) / m.height}%` }} />
          ))}
        </div>
      )}
      {one && (
        <div data-picture={one.n}>
          <div class="row">
            <b>Picture {one.n}</b> <span class="mut small" title={new Date(Date.parse(s.started) + one.t * 1000).toLocaleString()}>after {when(s, one.t)}</span>
            <button type="button" aria-label="Picture before" disabled={!online || one.n <= 1} onClick={() => pick(one.n - 1)}>‹</button>
            <button type="button" aria-label="Next picture" disabled={!online || one.n >= s.pictures} onClick={() => pick(one.n + 1)}>›</button>
            <button type="button" onClick={() => { follow.current = false; setOne(null); }}>Close</button>
          </div>
          <Zoomable src={one.src} alt={`Picture ${one.n}`} />
        </div>
      )}
      {err && <p class="bad small" role="status">{err}</p>}
      <div class="row">
        {job
          ? <><progress max={job.size || 1} value={job.done} aria-label="Download of the pictures" /><button type="button" onClick={() => abort.current?.abort()}>Cancel</button></>
          : <button type="button" disabled={!online || running} title={running ? "Stop the series first" : ""} onClick={get}>{s.video ? "Download video" : "Download all (ZIP)"}</button>}
        <button type="button" disabled={busy || !!off} title={off} onClick={onKeep}>{s.kept ? "Do not keep" : "Keep"}</button>
        <button type="button" class="danger" disabled={busy || !!off || !!job || running} title={off} onClick={onDelete}>Delete</button>
      </div>
    </div>
  );
}
