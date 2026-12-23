// A phone's session recordings (trait session/1, docs/SESSIONS.md): start one, mark a moment, stop it,
// and download its files. The files stay on the phone; a download fetches them piece by piece.
import { useEffect, useRef, useState } from "preact/hooks";
import { api, type ActionSpec, type CallResult } from "../api";
import { download, fmtBytes, fmtDuration } from "../download";
import { ago, every } from "../util";

/** The actions this card offers: they are not repeated under Actions. */
export const SESSION_ACTIONS = new Set(["session_start", "session_mark", "session_stop", "session_list", "session_info", "session_keep", "session_delete", "session_read"]);

interface Session { session: string; name: string; started: string; state: string; duration_s: number; ended_by?: string; inputs?: string[]; kept?: boolean; marks: number; bytes: number }
interface Listing { recording: string | null; sessions: Session[]; bytes: number; bytes_limit: number }
interface Info { files: { name: string; bytes: number }[]; marks: { t_s: number; text: string; by?: string }[]; problems?: string[]; silent_ranges?: unknown[] }

interface Heard { address: string; name: string | null; rssi: number | null; type?: string; seen: boolean }
const LOOK = "?";

/** While a session runs the card asks the phone this often whether it still does. */
const POLL_MS = 15_000;
const INPUTS: [string, string, string][] = [["sensors", "Sensors", "sensors"], ["audio", "Sound", "sound"], ["location", "Position", "position"], ["signal", "Signal", "signal strength"]];
const json = <T,>(r: CallResult) => (r.content?.find((c) => c.type === "json") as { data: T } | undefined)?.data;

export function Sessions({ id, actions, online, readOnly }: { id: string; actions: ActionSpec[]; online: boolean; readOnly: boolean }) {
  const [list, setList] = useState<Listing | null>(null);
  const [at, setAt] = useState(0);
  const seen = useRef(0);
  const [msg, setMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const [busy, setBusy] = useState("");
  const [name, setName] = useState("");
  const [on, setOn] = useState<Record<string, boolean>>({ sensors: true });
  const [mark, setMark] = useState("");
  const [signal, setSignal] = useState("");
  const [heard, setHeard] = useState<Heard[]>([]);
  const [open, setOpen] = useState<string | null>(null);
  const [, tick] = useState(0);
  const current = useRef(id);
  current.current = id;
  const start = actions.find((a) => a.name === "session_start");
  const inputs = INPUTS.filter(([k]) => k !== "signal" && start?.input_schema?.properties?.[k]);
  const canSignal = !!start?.input_schema?.properties?.signal && actions.some((a) => a.name === "scan");
  const off = readOnly ? "The device is read-only" : !online ? "The device is offline" : "";

  /** [quiet]: a look in the background says nothing when it fails. */
  async function load(quiet = false) {
    const r = await api.call(id, "session_list", {}, { history: false });
    if (current.current !== id) return;
    const l = json<Listing>(r);
    if (r.ok && l) { setList(l); setAt(seen.current = Date.now()); } else if (!quiet) setMsg({ ok: false, text: r.error ?? "no answer" });
  }
  useEffect(() => { setList(null); setOpen(null); setMsg(null); setSignal(""); setHeard([]); }, [id]);
  useEffect(() => { if (online) load(); }, [id, online]);
  const running = list?.sessions.find((s) => s.session === list.recording);
  // it can end elsewhere (its time is up, the app, an AI agent) or begin there: looked at now and then
  // while one runs, else when the page is shown again
  const runs = !!running;
  useEffect(() => {
    if (!online) return;
    if (runs) return every(POLL_MS, () => { if (Date.now() - seen.current > POLL_MS / 2) load(true); });
    const v = () => { if (document.visibilityState === "visible") load(true); };
    document.addEventListener("visibilitychange", v);
    return () => document.removeEventListener("visibilitychange", v);
  }, [id, online, runs]);
  // the time runs here: no request to the phone for it
  useEffect(() => { if (!running) return; const t = setInterval(() => tick((n) => n + 1), 1000); return () => clearInterval(t); }, [running?.session]);

  /** The Bluetooth LE devices near the phone, to choose from. */
  async function look() {
    setSignal(""); setBusy("scan"); setMsg(null);
    const r = await api.call(id, "scan", {}, { history: false });
    if (current.current !== id) return;
    setBusy("");
    const near = (json<{ devices: Heard[] }>(r)?.devices ?? []).filter((d) => d.seen && d.type !== "classic");
    if (r.ok) setHeard(near);
    setMsg(!r.ok ? { ok: false, text: r.error ?? "error" } : near.length ? { ok: true, text: `${near.length} Bluetooth device${near.length === 1 ? "" : "s"} heard: choose one` } : { ok: false, text: "No Bluetooth LE device heard" });
  }

  async function act(action: string, args: Record<string, unknown>, done: string) {
    setBusy(action); setMsg(null);
    const r = await api.call(id, action, args, { history: false });
    setBusy("");
    setMsg(r.ok ? (done ? { ok: true, text: done } : null) : { ok: false, text: r.error ?? "error" });
    if (r.ok || !r.auth) await load();
    return r.ok;
  }

  return (
    <section class="card" id="sessions" data-sessions>
      <h2>Sessions</h2>
      <p class="mut small" style="margin-top:-6px">The phone records by itself, up to an hour, also with its screen off. The files stay on the phone until you download them.</p>
      {running ? (
        <div class="sesrun" data-running={running.session}>
          <div><b class="bad">● Recording</b> {running.name || "session"} <span class="mut">· {fmtDuration(running.duration_s + (Date.now() - at) / 1000)} · {(running.inputs ?? []).map((i) => INPUTS.find(([k]) => k === i)?.[2] ?? i).join(", ")} · {running.marks} mark{running.marks === 1 ? "" : "s"}</span></div>
          <form class="row" onSubmit={async (e) => { e.preventDefault(); if (await act("session_mark", mark ? { text: mark } : {}, "Marked")) setMark(""); }}>
            <input type="text" aria-label="What happens now" placeholder="what happens now (optional)" maxLength={200} value={mark} onInput={(e) => setMark((e.target as HTMLInputElement).value)} style="flex:1 1 140px;min-width:0" />
            <button type="submit" class="primary" disabled={!!busy || !!off} title={off}>Mark</button>
            <button type="button" disabled={!!busy || !!off} title={off} onClick={() => act("session_stop", {}, "")}>{busy === "session_stop" ? "Stopping…" : "Stop recording"}</button>
          </form>
        </div>
      ) : (
        <form class="sesnew" onSubmit={async (e) => {
          e.preventDefault();
          const args: Record<string, unknown> = Object.fromEntries(inputs.map(([k]) => [k, !!on[k]]));
          if (name.trim()) args.name = name.trim();
          if (signal) args.signal = signal;
          if (await act("session_start", args, "")) setName("");
        }}>
          <div class="row">
            {inputs.map(([k, label]) => <label class="row" style="gap:4px"><input type="checkbox" name={k} checked={!!on[k]} onChange={(e) => setOn({ ...on, [k]: (e.target as HTMLInputElement).checked })} />{label}</label>)}
            {canSignal && <select aria-label="Signal strength of" value={signal} disabled={!!busy || !!off} onChange={(e) => { const v = (e.target as HTMLSelectElement).value; if (v === LOOK) look(); else setSignal(v); }}>
              <option value="">{busy === "scan" ? "Looking for devices…" : "No signal strength"}</option>
              <option value="wifi">Signal of the Wi-Fi</option>
              {heard.map((d) => <option value={d.address}>Signal of {d.name || d.address}{d.rssi == null ? "" : ` (${d.rssi} dBm)`}</option>)}
              <option value={LOOK}>Look for Bluetooth devices…</option>
            </select>}
          </div>
          <div class="row">
            <input type="text" aria-label="Name of the session" placeholder="name (optional)" maxLength={200} value={name} onInput={(e) => setName((e.target as HTMLInputElement).value)} style="flex:1 1 140px;min-width:0" />
            <button type="submit" class="primary" disabled={!!busy || !!off || !(signal || inputs.some(([k]) => on[k]))} title={off}>{busy === "session_start" ? "Starting…" : "Start recording"}</button>
          </div>
        </form>
      )}
      {msg && <p class={"small " + (msg.ok ? "ok" : "bad")} role="status">{msg.text}</p>}
      {!online && !list && <p class="mut">The device is offline: its sessions show once it is back.</p>}
      {list && !list.sessions.length && <p class="mut">No sessions yet.</p>}
      {list?.sessions.filter((s) => s !== running).map((s) => (
        <details class="group ses" key={s.session} data-session={s.session} open={open === s.session} onToggle={(e) => { const o = (e.target as HTMLDetailsElement).open; if (o) setOpen(s.session); else if (open === s.session) setOpen(null); }}>
          <summary>{s.name || "Session"} <span class="mut">· {fmtDuration(s.duration_s)} · {fmtBytes(s.bytes)} · <span title={new Date(s.started).toLocaleString()}>{ago(s.started)}</span>{s.kept ? " · kept" : ""}</span></summary>
          {open === s.session && <Files id={id} s={s} online={online} off={off} busy={!!busy} onKeep={() => act("session_keep", { session: s.session, keep: !s.kept }, "")}
            onDelete={() => { if (confirm(`Delete the session “${s.name || s.session}” with all its files from the phone?`)) act("session_delete", { session: s.session }, "Deleted"); }} />}
        </details>
      ))}
      {list && list.sessions.length > 0 && <p class="mut small">{fmtBytes(list.bytes)} of {fmtBytes(list.bytes_limit)} used on the phone. When it is full, the oldest go first, except kept ones. <button type="button" class="link" disabled={!online || !!busy} onClick={() => load()}>Refresh</button></p>}
    </section>
  );
}

function Files({ id, s, online, off, busy, onKeep, onDelete }: { id: string; s: Session; online: boolean; off: string; busy: boolean; onKeep: () => void; onDelete: () => void }) {
  const [info, setInfo] = useState<Info | null>(null);
  const [err, setErr] = useState("");
  const [job, setJob] = useState<{ file: string; done: number; size: number } | null>(null);
  const abort = useRef<AbortController | null>(null);
  useEffect(() => {
    let gone = false;
    api.call(id, "session_info", { session: s.session }, { history: false }).then((r) => {
      if (gone) return;
      const i = json<Info>(r);
      if (r.ok && i) setInfo(i); else setErr(r.error ?? "no answer");
    });
    // leaving the page or closing the session ends its download
    return () => { gone = true; abort.current?.abort(); };
  }, [id, s.session]);

  async function get(file: string, size: number) {
    const ctl = (abort.current = new AbortController());
    setErr(""); setJob({ file, done: 0, size });
    try {
      const blob = await download((offset, length) => api.call(id, "session_read", { session: s.session, file, offset, length }, { history: false }), ctl.signal, (done, total) => setJob({ file, done, size: total }));
      if (!blob) return;
      const a = document.createElement("a");
      a.href = URL.createObjectURL(blob);
      a.download = `${s.session}-${file}`;
      a.click();
      setTimeout(() => URL.revokeObjectURL(a.href), 60_000);
    } catch (e) {
      setErr(`${file}: ${(e as Error).message}`);
    } finally { if (abort.current === ctl) setJob(null); }
  }

  return (
    <div class="sesfiles">
      {s.ended_by && s.ended_by !== "stopped" && <p class="mut small">Ended: {s.ended_by === "max_minutes" ? "its time was up" : s.ended_by}</p>}
      {!info && !err && <p class="mut">Loading…</p>}
      {info?.files.map((f) => (
        <div class="mrow" data-file={f.name}>
          <span class="mono small">{f.name} <span class="mut">{fmtBytes(f.bytes)}</span></span>
          {job?.file === f.name
            ? <><progress max={job.size || 1} value={job.done} aria-label={`Download of ${f.name}`} /><button type="button" onClick={() => abort.current?.abort()}>Cancel</button></>
            : <button type="button" disabled={!!job || !online} onClick={() => get(f.name, f.bytes)}>Download</button>}
        </div>
      ))}
      {info && info.marks.length > 0 && <div class="small" data-marks><b>Marks</b>{info.marks.map((m) => <div><span class="mono">{fmtDuration(m.t_s)}</span> {m.text || <span class="mut">(no text)</span>}{m.by && <span class="mut"> · {m.by}</span>}</div>)}</div>}
      {info?.problems?.map((p) => <p class="bad small">{p}</p>)}
      {err && <p class="bad small" role="status">{err}</p>}
      <div class="row">
        <button type="button" disabled={busy || !!off} title={off} onClick={onKeep}>{s.kept ? "Do not keep" : "Keep"}</button>
        <button type="button" class="danger" disabled={busy || !!off || !!job} title={off} onClick={onDelete}>Delete</button>
      </div>
    </div>
  );
}
