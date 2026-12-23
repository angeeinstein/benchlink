// One device: state and emergency stop, its picture (screen or camera), controls, live values with
// charts, actions, SCPI console, measurement history, recent requests and events.
import { useEffect, useMemo, useRef, useState } from "preact/hooks";
import { foldRuns, whenText, whoText } from "../activityText";
import { Manage } from "./DeviceManage";
import { Series, SERIES_ACTIONS } from "./Series";
import { Sessions, SESSION_ACTIONS } from "./Sessions";
import BLP, { type PanelDev } from "virtual:panels";
import { api, HttpError, imageUrl, type Access, type ActionSpec, type CallResult, type ContentItem, type DeviceDetail, type DeviceSummary, type HistoryEntry, type JsonSchema } from "../api";
import { ByHand, exposed, handArgs, handTimeout, type Hand } from "../components/ByHand";
import { ContentItems, Result, Zoomable } from "../components/Content";
import { AlertBanner } from "../components/AlertBanner";
import { PanelMount } from "../components/PanelMount";
import { TeleChart } from "../components/TeleChart";
import { useTelemetryWindow } from "../telemetryWindow";
import { ago, errText, fmtChannel, isOnOff } from "../util";
import { ACCESS_HELP, ACCESS_LABEL, argsText, callerText, eventText, human, levelText, notReachable } from "../labels";

const accessOf = (a: ActionSpec): Access => a.access ?? "normal";

/**
 * Runs an action as a person in the dashboard, who may run everything the device offers
 * (docs/DEVICE_MODEL.md section 4): it asks first only where the device wants it (confirm, check_action).
 */
async function run(device: string, a: ActionSpec, args: Record<string, unknown>, opts: { history?: boolean; actions?: ActionSpec[] } = {}): Promise<CallResult & { refused?: boolean }> {
  const no = await BLP.ask({ id: device, csrf: api.csrf(), actions: opts.actions ?? [a] }, a, args, `Run “${a.ui?.label ?? human(a.name)}” on ${device}`);
  return no ?? api.call(device, a.name, args, { history: opts.history });
}

export function DevicePage({ id }: { id: string }) {
  const [d, setD] = useState<DeviceDetail | null>(null);
  const [live, setLive] = useState<DeviceSummary | null>(null);
  const [err, setErr] = useState("");
  const [log, setLog] = useState<{ action: string; args: unknown; res: CallResult; at: string }[]>([]);
  const [histKey, setHistKey] = useState(0);
  // answers for another device (the page moved on) are dropped
  const current = useRef(id);
  current.current = id;
  const load = () => { const want = id; return api.device(want).then((x) => { if (current.current === want) { setD(x); setErr(""); } }, (e) => { if (current.current === want) setErr(e instanceof HttpError && e.status === 404 ? `There is no device '${want}' (any more): it may have been deleted.` : errText(e)); }); };
  useEffect(() => { setD(null); load(); }, [id]);
  // state and alert when they change (PROTOCOL.md 3.12), read again after an action here that changes them
  const poll = () => api.deviceSummary(id).then((x) => { if (x) setLive(x); }, () => {});
  const [stopState, setStopState] = useState<{ text: string; cls: string } | null>(null);
  useEffect(() => {
    poll();
    // without a dev: the samples come through the stream below
    BLP.setCsrf(api.csrf());
    return BLP.live(id, (x) => setLive((old) => ({ ...old, ...x })));
  }, [id]);
  // live values: every new sample while the page shows a device with telemetry
  const [streamed, setStreamed] = useState<DeviceSummary["telemetry_latest"]>(null);
  const hasTelemetry = !!(d?.manifest?.telemetry?.length || d?.telemetry_latest);
  useEffect(() => { setStreamed(null); return hasTelemetry ? BLP.stream({ id, csrf: api.csrf() }, setStreamed) : undefined; }, [id, hasTelemetry]);
  // the manifest can change when the device (re)connects, e.g. the first time: load the details again
  const wasOnline = useRef<boolean | undefined>(undefined);
  useEffect(() => {
    const now = live?.online;
    if (now === undefined) return;
    if (now && (wasOnline.current === false || (d && !d.manifest))) load();
    wasOnline.current = now;
  }, [live?.online]);
  useEffect(() => { wasOnline.current = undefined; rev.current = undefined; }, [id]);
  // other actions, or another choice for AI agents: also when the device was never seen offline
  const rev = useRef<string | undefined>(undefined);
  useEffect(() => {
    const now = live?.manifest_rev;
    if (now && rev.current && now !== rev.current) load();
    if (now) rev.current = now;
  }, [live?.manifest_rev]);
  if (!d) return err ? <div class="notice err">{err} <a href="/app/devices">All devices</a></div> : <p class="mut">Loading…</p>;

  const m = d.manifest, actions = m?.actions ?? [];
  const online = live?.online ?? d.device.online, readOnly = live?.read_only ?? d.device.read_only, alert = live ? live.last_alert : d.last_alert;
  const dev: PanelDev = { id, csrf: api.csrf(), online, read_only: readOnly, actions, traits: m?.traits ?? [], telemetry: m?.telemetry ?? [], telemetry_latest: d.telemetry_latest, last_alert: d.last_alert, last_image_id: d.last_image_id, label: d.device.label };
  const updater = actions.find((a) => a.name === "app_update" && a.access === "dashboard");
  const updateCheck = actions.find((a) => a.name === "app_update_check" && a.access === "dashboard");
  const view = actions.find((a) => a.name === "screenshot") ?? (m?.traits?.includes("camera/1") ? actions.find((a) => a.name === "capture") : undefined);
  // a camera's light (camera/1 set_light): switched in the camera card, not in Actions
  const lightAct = view?.name === "capture" ? actions.find((a) => a.name === "set_light") : undefined;
  // a phone's session recordings have a card of their own
  const sessions = !!m?.traits?.includes("session/1") && actions.some((a) => a.name === "session_start");
  // and its picture series
  const series = !!m?.traits?.includes("series/1") && actions.some((a) => a.name === "series_start");
  const panels = m ? BLP.panelsFor(dev, "device") : [];
  const covered = new Set(panels.flatMap((p) => BLP.covers(p)));
  // every request also shows in "Recent requests and events": load it again after one
  const addLog = (action: string, args: unknown, res: CallResult) => { setLog((l) => [{ action, args, res, at: new Date().toLocaleTimeString() }, ...l].slice(0, 15)); load(); };
  const afterRun = (a: ActionSpec, res: CallResult) => { if (res.ok && !a.mutating) setHistKey((k) => k + 1); };

  async function stop() {
    if (stopState?.cls === "mut") return;
    setStopState({ text: "Stopping…", cls: "mut" });
    const r = await api.estop(id);
    const res = ("results" in r && r.results ? r.results[id] : (r as CallResult)) ?? { ok: false, error: "no answer" };
    setStopState(res.ok ? { text: "Stopped ✓ " + new Date().toLocaleTimeString(), cls: "ok" }
      : notReachable(res.error) ? { text: "Offline: benchlink cannot reach it, check it on the bench.", cls: "bad" }
      : { text: "Stop FAILED: " + (res.error ?? "unknown error"), cls: "bad" });
    addLog("emergency_stop", {}, res);
  }

  return (
    <div class="devpage">
      <section class="card devhead">
        <div class="row" style="justify-content:space-between;align-items:flex-start">
          <div style="min-width:0;flex:1">
            <h1 class="devtitle"><span class={"dot" + (online ? " on" : "")} />{d.device.label || id} {d.device.label && <span class="mut lbl mono">{id}</span>}</h1>
            {d.device.gateway_id && <div class="mut small via" data-via={d.device.gateway_id}>via <a href={"/app/devices/" + encodeURIComponent(d.device.gateway_id)}>{d.device.gateway_id}</a>: plugged into it</div>}
            <div class="mut meta">
              {online ? <span class="ok">online{d.device.connected_since ? " since " + ago(d.device.connected_since) : ""}</span> : <span class="bad">offline · seen {ago(d.device.last_seen)}</span>}
              {m ? ` · ${m.vendor} ${m.model}` : " · waiting for its first connection"}{m?.kind ? ` · ${human(m.kind)}` : ""}
            </div>
            <div class="badges">
              <span class={"badge" + (readOnly ? " warn" : "")} title={readOnly ? "AI agents and this page can only read (Manage → Allow writes)" : "AI agents and this page may change the instrument"}>{readOnly ? "read-only" : "read/write"}</span>
            </div>
            {m?.description && <p class="mut desc">{m.description}</p>}
            <AlertBanner id={id} alert={alert} onDismissed={() => { poll(); load(); }} />
          </div>
          <div class="headbtns">
            {/* the polled summary is current: a phone that starts sharing its flash gets its STOP without a reload */}
            {(live ? live.outputs : m?.outputs !== false) && <button class="stop big" onClick={stop} disabled={stopState?.cls === "mut"}>STOP</button>}
            {stopState && <span class={"small stopstate " + stopState.cls} role="status">{stopState.text}</span>}
            {m?.local_url && /^https?:\/\//.test(m.local_url) && (
              <span class="ownpage">
                <a class="btn" href={m.local_url} target="_blank" rel="noopener noreferrer" data-local-url>Open its own page</a>
                <span class="mut small">only in the same network</span>
              </span>
            )}
            {m?.remote_screen && online && <a class="btn" href={"/app/devices/" + encodeURIComponent(id) + "/screen"} data-remote-screen>Remote screen</a>}
          </div>
        </div>
      </section>

      <nav class="jump" aria-label="Sections of this page">
        {([[view, "picture", view?.name === "capture" ? "Camera" : "Screen"], [panels.length > 0, "controls", "Controls"], [m?.telemetry?.length || d.telemetry_latest, "tele", "Values"], [sessions, "sessions", "Sessions"], [true, "actions", "Actions"], [true, "history", "History"], [true, "recent", "Activity"], [true, "manage", "Manage"]] as [unknown, string, string][])
          .filter(([show]) => !!show).map(([, to, label]) => <a href={"#" + to}>{label}</a>)}
      </nav>

      <div class="devgrid">
        <div class="col">
          {view && <Picture id={id} spec={view} light={lightAct} online={online} readOnly={readOnly} lastImage={d.last_image_id} onAccess={load} onKept={() => setHistKey((k) => k + 1)} />}
          {panels.length > 0 && (
            <section class="card" id="controls">
              <h2>Controls</h2>
              <div class="panels">{panels.map((p) => <PanelMount panel={p} dev={dev} log={(a, args, res) => addLog(a, args, res as CallResult)} />)}</div>
            </section>
          )}
          {(m?.telemetry?.length || d.telemetry_latest) ? <Telemetry id={id} channels={m?.telemetry ?? []} latest={newest(streamed, live?.telemetry_latest ?? d.telemetry_latest)} /> : null}
          {log.length > 0 && (
            <section class="card">
              <h2>Output</h2>
              {log.map((e) => (
                <div class="logentry">
                  <div><b>{human(e.action)}</b> <span class="mut">{argsText(e.args)}</span> <span class={e.res.ok ? "ok" : "bad"}>{e.res.ok ? "ok" : "error"}</span> <span class="mut" title={(e.res.duration_ms ?? 0) + " ms"}>· {e.at}</span></div>
                  <Result res={e.res} />
                </div>
              ))}
            </section>
          )}
        </div>
        <div class="col">
          {sessions && <Sessions id={id} actions={actions} online={online} readOnly={readOnly} />}
          {series && <Series id={id} actions={actions} online={online} readOnly={readOnly} />}
          {updater && <AppUpdate id={id} online={online} readOnly={readOnly} remote={!!m?.remote_screen} version={d.device.agent_version} />}
          <Actions id={id} actions={actions.filter((a) => a.name !== "emergency_stop" && a.name !== view?.name && a !== lightAct && a !== updater && a !== updateCheck && !(sessions && SESSION_ACTIONS.has(a.name)) && !(series && SERIES_ACTIONS.has(a.name)))} covered={covered} online={online} readOnly={readOnly} onRun={(a, args, res, inline) => { if (!inline) addLog(a.name, args, res); afterRun(a, res); }} />
          {m?.supports_scpi && <Scpi id={id} readOnly={readOnly} online={online} />}
        </div>
      </div>

      <History id={id} key={histKey} />
      <section class="card" id="recent">
        <h2>Activity</h2>
        <p class="mut small" style="margin-top:-6px">Recent requests (from AI agents and this dashboard) and events of this device.</p>
        <div class="log">
          {foldRuns(d.audit).map(({ row: a, count, oldest }) => (
            <div class={"entry" + (a.ok ? "" : " err")} data-count={count}>
              <div class="l1"><span class="act" title={a.action}>{human(a.action)}</span>{count > 1 && <span class="badge" title={`${count} identical requests in a row`}>×{count}</span>}<span class={a.ok ? "ok" : "bad"}>{a.ok ? "ok" : "error"}</span><span class="mut" style="margin-left:auto" title={new Date(a.ts).toLocaleString() + " · " + a.duration_ms + " ms"}>{whenText(a.ts, oldest, count)}</span></div>
              <div class="mut">{whoText(a)}</div>
              {a.args && a.args !== "{}" && <div class="args">{argsText(a.args).slice(0, 160)}</div>}
              {!a.ok && a.error && <div class="bad">{a.error.slice(0, 200)}</div>}
            </div>
          ))}
          {d.events.map((ev) => (
            <div class="entry"><div class="l1"><span class={"act lv-" + (ev.level ?? "info")} title={ev.name}>{human(ev.name)}</span><span class={"lv-" + (ev.level ?? "info")}>{levelText(ev.level)}</span><span class="mut" style="margin-left:auto" title={new Date(ev.ts).toLocaleString()}>{ago(ev.ts)}</span></div><div class="args">{eventText(ev.data).slice(0, 300)}</div></div>
          ))}
          {!d.audit.length && !d.events.length && <p class="mut">Nothing yet.</p>}
        </div>
        <p><a href={"/app/activity?device=" + encodeURIComponent(id)}>All activity of {id} →</a></p>
      </section>
      <Manage d={d} readOnly={readOnly} onChange={() => { load(); poll(); }} />
      {m?.traits?.length ? <p class="mut small">Capabilities: {m.traits.join(", ")} (shared conventions this device follows)</p> : null}
    </div>
  );
}

// -- picture: screenshot or camera ---------------------------------------------------------------------
function Picture({ id, spec, light, online, readOnly, lastImage, onAccess, onKept }: { id: string; spec: ActionSpec; light?: ActionSpec; online: boolean; readOnly: boolean; lastImage: number | null; onAccess: () => void; onKept: () => void }) {
  const isCam = spec.name === "capture";
  // light for each picture (capture's light argument), and the light switched on or off (set_light)
  const canLight = !!spec.input_schema?.properties?.light;
  const [withLight, setWithLight] = useState(false);
  const [lightState, setLightState] = useState("");
  const [hand, setHand] = useState<Hand>({});
  const cams = (spec.input_schema?.properties?.camera?.enum as string[] | undefined) ?? [];
  const [src, setSrc] = useState<string | null>(lastImage != null ? imageUrl(id, lastImage) : null);
  const [state, setState] = useState("");
  const [auto, setAuto] = useState("0");
  const [cam, setCam] = useState(cams[0] ?? "");
  const busy = useRef(false);
  const access = accessOf(spec);
  const off = access === "none";
  // the auto refresh loop reads the current camera and mode (they can change while it runs)
  const now = useRef({ access, cam, withLight, hand });
  now.current = { access, cam, withLight, hand };
  async function shoot(keep: boolean) {
    if (busy.current) return null;
    busy.current = true;
    if (keep) setState("loading…");
    try {
      const { cam: c, withLight: l, hand: h } = now.current;
      const args: Record<string, unknown> = { ...(c ? { camera: c } : {}), ...handArgs(h, spec.input_schema?.properties) };
      if (l && canLight) args.light = true;
      const res = await api.call(id, spec.name, args, { history: keep, timeoutMs: handTimeout(h, spec.input_schema?.properties) });
      const img = (res.content ?? []).find((c) => c.type === "image");
      if (img) { setSrc(`data:${img.mime_type};base64,${img.data}`); setState(new Date().toLocaleTimeString() + " · " + (res.duration_ms ?? 0) + " ms" + how(res)); if (keep) onKept(); }
      else setState("Error: " + (res.error ?? "no image"));
      return res;
    } finally { busy.current = false; }
  }
  const how = (r: CallResult) => { const e = exposed(r.content?.find((c) => c.type === "json")?.data); return e && " · " + e; };
  // sequential auto refresh while the tab is visible; errors back off to 3 s
  useEffect(() => {
    if (auto === "0") return;
    let stop = false;
    (async () => {
      while (!stop) {
        const t0 = Date.now();
        let wait = 1000;
        if (document.visibilityState === "visible" && now.current.access !== "none") {
          const res = await shoot(false);
          if (res?.auth) { setAuto("0"); break; }
          const period = auto === "live" ? 0 : Number(auto) * 1000;
          wait = res && !res.ok ? Math.max(period, 3000) : Math.max(150, period - (Date.now() - t0));
        }
        await new Promise((r) => setTimeout(r, wait));
      }
    })();
    return () => { stop = true; };
  }, [auto, cam]);
  // the light of the camera chosen above where it has one, else the first camera with a light (named)
  const lightCams = (light?.input_schema?.properties?.camera?.enum as string[] | undefined) ?? [];
  const lightCam = lightCams.includes(cam) ? cam : lightCams[0] ?? "";
  const lightAccess = light ? accessOf(light) : "normal";
  async function switchLight(on: boolean) {
    setLightState(on ? "switching on…" : "switching off…");
    const res = await api.call(id, "set_light", lightCam ? { on, camera: lightCam } : { on }, { history: false });
    const which = lightCams.length > 1 || (cams.length > 1 && lightCam !== cam) ? ` (${lightCam})` : "";
    setLightState(res.ok ? (on ? "light on" : "light off") + which : "Error: " + (res.error ?? "unknown error"));
  }
  async function setMode(a: Access) {
    // the same choice as Manage → AI agents → Camera; a camera without categories: its picture alone
    const v = a === floor ? null : a;
    const r = spec.category ? await api.setCategoryAccess(id, spec.category, v) : await api.setAccess(id, spec.name, v);
    if (!r.ok) setState("Error: " + (r.error ?? "could not change the mode"));
    onAccess();
  }
  const floor = spec.access_min ?? spec.access_default ?? access;
  const order: Access[] = ["normal", "explicit", "dashboard", "none"];
  const modes: [Access, string, string][] = [["normal", "Free", "AI agents take pictures whenever they need one"], ["explicit", "Ask first", "AI agents take a picture only when you ask for one"], ["dashboard", "No", "AI agents cannot use the camera"]];
  return (
    <section class="card picture" id="picture">
      <h2>{isCam ? "Camera" : "Screen"}</h2>
      {isCam && (
        <div class="seg" role="group" aria-label="The camera for AI agents">
          <span class="mut small">AI agents:</span>
          {modes.filter(([a]) => order.indexOf(a) >= order.indexOf(floor)).map(([a, label, title]) => (
            <button class={a === access ? "primary" : ""} aria-pressed={a === access} title={title} onClick={() => a !== access && setMode(a)}>{label}</button>
          ))}
        </div>
      )}
      <div class="screen">{src ? <Zoomable src={src} alt={(isCam ? "picture" : "screen") + " of " + id} /> : <span class="mut">No {isCam ? "picture" : "screenshot"} yet.</span>}</div>
      <div class="row bar">
        <button class="primary" disabled={!online || off} onClick={() => shoot(true)}>{isCam ? "Take picture" : "Screenshot"}</button>
        {cams.length > 1 && <select value={cam} onChange={(e) => setCam((e.target as HTMLSelectElement).value)} aria-label="Camera">{cams.map((c) => <option>{c}</option>)}</select>}
        <select value={auto} disabled={!online || off} onChange={(e) => setAuto((e.target as HTMLSelectElement).value)} aria-label="Auto refresh" title="Refreshed frames are not kept in the history">
          <option value="0">auto: off</option><option value="1">every 1 s</option><option value="2">every 2 s</option><option value="5">every 5 s</option><option value="10">every 10 s</option><option value="live">live</option>
        </select>
        <span class="mut small">{state}</span>
      </div>
      {(canLight || light) && (
        <div class="row bar" data-light>
          {canLight && <label class="small"><input type="checkbox" checked={withLight} onChange={(e) => setWithLight((e.target as HTMLInputElement).checked)} /> with light</label>}
          {light && <>
            <button disabled={!online || readOnly || lightAccess === "none"} onClick={() => switchLight(true)} title={lightCam ? "the light of " + lightCam : undefined}>Light on</button>
            <button disabled={!online || readOnly || lightAccess === "none"} onClick={() => switchLight(false)}>Light off</button>
            <span class="mut small">{lightState || (readOnly ? "read-only: the light cannot be switched" : lightAccess === "none" ? "the light is switched off for everyone (Manage)" : "")}</span>
          </>}
        </div>
      )}
      {isCam && <ByHand props={spec.input_schema?.properties} value={hand} onChange={setHand} />}
    </section>
  );
}

// -- telemetry: newest values and charts ---------------------------------------------------------------
function Telemetry({ id, channels, latest }: { id: string; channels: { name: string; unit?: string; label?: string }[]; latest: DeviceSummary["telemetry_latest"] }) {
  const [win, setWin] = useState(15);
  const [chartsOpen, setChartsOpen] = useState(() => window.matchMedia("(min-width:900px)").matches);
  const { series: pts, range } = useTelemetryWindow(id, win);
  const names = [...new Set([...channels.map((c) => c.name), ...Object.keys(pts)])];
  const byName = Object.fromEntries(channels.map((c) => [c.name, c]));
  return (
    <section class="card" id="tele">
      <h2>Live values</h2>
      <div class="ros">
        {names.slice(0, 12).map((n) => <div class="ro" data-ch={n}><b>{fmtChannel(n, latest?.values[n])}{byName[n]?.unit && !isOnOff(n) && <small>{byName[n].unit}</small>}</b><span>{byName[n]?.label ?? n}</span></div>)}
        {!latest && <span class="mut">No telemetry received yet.</span>}
      </div>
      <div class="row bar">
        <label class="mut small">Window <select value={win} onChange={(e) => setWin(Number((e.target as HTMLSelectElement).value))}>{[5, 15, 60, 360, 1440].map((w) => <option value={w}>{w < 60 ? w + " min" : w / 60 + " h"}</option>)}</select></label>
        {latest && <span class="mut small">newest sample {ago(latest.t)}</span>}
        <a class="btn small" href={`/dashboard/api/telemetry/${encodeURIComponent(id)}/csv?minutes=${win}`} download data-tele-csv>Download CSV</a>
      </div>
      {/* charts: open on wide screens, folded on phones (they make the page long) */}
      <details class="chartbox" open={chartsOpen} onToggle={(e) => setChartsOpen((e.currentTarget as HTMLDetailsElement).open)}>
        <summary>Charts <span class="mut">({names.length})</span></summary>
        <div class="charts">{names.map((n) => <TeleChart title={(byName[n]?.label ?? n) + (byName[n]?.unit ? ` [${byName[n].unit}]` : "")} pts={pts[n] ?? []} from={range[0]} to={range[1]} onOff={isOnOff(n)} />)}</div>
      </details>
    </section>
  );
}

const ADVANCED = "Advanced: testing and service";

// -- actions: grouped forms ---------------------------------------------------------------------------
function Actions({ id, actions, covered, online, readOnly, onRun }: { id: string; actions: ActionSpec[]; covered: Set<string>; online: boolean; readOnly: boolean; onRun: (a: ActionSpec, args: unknown, res: CallResult, inline?: boolean) => void }) {
  const groups = useMemo(() => {
    const g = new Map<string, ActionSpec[]>();
    const grouped = actions.some((a) => a.ui?.group && !a.advanced);
    // what is for testing and service comes last, folded
    for (const a of [...actions].sort((x, y) => +!!x.advanced - +!!y.advanced)) { const k = a.advanced ? ADVANCED : grouped ? a.ui?.group ?? "Other" : a.mutating ? "Changes the instrument" : "Read / measure"; if (!g.has(k)) g.set(k, []); g.get(k)!.push(a); }
    for (const list of g.values()) list.sort((x, y) => (x.ui?.order ?? 0) - (y.ui?.order ?? 0));
    return [...g.entries()];
  }, [actions]);
  if (!actions.length) return (
    <section class="card" id="actions"><h2>Actions</h2>
      <p class="mut">No actions yet: they appear once the device has connected. Is the benchlink app, the PC agent or the device's firmware running? A phone, scope or PC that lost its pairing pairs again (Devices, + Add device); for own firmware, Manage → New key gives a new key.</p>
    </section>
  );
  return (
    <section class="card" id="actions">
      <h2>Actions</h2>
      {!online ? <p class="notice small" data-actions-note>The device is offline: actions can run again once its agent connects.</p>
        : readOnly ? <p class="notice small" data-actions-note>Read-only: actions that change the instrument are off (Manage → Allow writes).</p> : null}
      {groups.map(([g, list]) => {
        const inPanel = list.every((a) => covered.has(a.name));
        return (
          <details class="group" open={!inPanel && g !== ADVANCED}>
            <summary>{g} <span class="mut">({list.length}){inPanel ? " · also in Controls" : ""}</span></summary>
            {list.map((a) => <ActionForm key={a.name + " " + JSON.stringify(a.input_schema ?? {})} id={id} a={a} actions={actions} online={online} readOnly={readOnly} onRun={onRun} />)}
          </details>
        );
      })}
    </section>
  );
}

type Field = { name: string; spec: JsonSchema & { ui?: Record<string, unknown> }; required: boolean };
function fieldValue(f: Field, raw: string | boolean | undefined): unknown {
  const t = f.spec.type;
  if (raw === undefined || raw === "") return undefined;
  if (Array.isArray(f.spec.enum)) return JSON.parse(raw as string);
  if (t === "boolean") return raw === true || raw === "true";
  if (t === "number" || t === "integer") return Number(raw);
  if (t === "object" || t === "array") return JSON.parse(raw as string);
  return raw;
}
function ActionForm({ id, a, actions, online, readOnly, onRun }: { id: string; a: ActionSpec; actions: ActionSpec[]; online: boolean; readOnly: boolean; onRun: (a: ActionSpec, args: unknown, res: CallResult, inline?: boolean) => void }) {
  const props = Object.entries(a.input_schema?.properties ?? {});
  const req = new Set(a.input_schema?.required ?? []);
  const fields: Field[] = props.map(([name, spec]) => ({ name, spec, required: req.has(name) }));
  // start values: the schema's default; a required choice without one starts at the option it shows
  // (the form is keyed by its schema: a changed schema starts a fresh form)
  const [vals, setVals] = useState<Record<string, string | boolean | undefined>>(() => Object.fromEntries(fields.map((f) => {
    const e = f.spec.enum;
    if (Array.isArray(e)) return [f.name, f.spec.default !== undefined ? JSON.stringify(f.spec.default) : f.required && e.length ? JSON.stringify(e[0]) : undefined];
    const d = f.spec.default;
    // objects and arrays are edited as JSON text; other defaults are kept as they are
    return [f.name, d === undefined ? undefined : typeof d === "object" && d !== null ? JSON.stringify(d) : (d as string)];
  })));
  // choices that come from the device (ui.options_from), read again when the field gets the focus: a new
  // recording or battery is in the list without a reload; without them the field stays a text field
  const [lists, setLists] = useState<Record<string, { value: string; label: string }[]>>({});
  const loadList = (f: Field) => BLP.options({ id, csrf: api.csrf(), online, actions }, f.spec).then((list) => {
    if (list) setLists((x) => ((!list.length && !x[f.name]) || JSON.stringify(x[f.name]) === JSON.stringify(list) ? x : { ...x, [f.name]: list }));
  });
  useEffect(() => { if (online) for (const f of fields) if (f.spec.ui?.options_from) loadList(f); }, [online]);
  const [busy, setBusy] = useState(false);
  const [inline, setInline] = useState<CallResult | null>(null);
  const access = accessOf(a);
  const why = access === "none" ? "Off: cannot be run through benchlink (Manage → AI agents)" : a.mutating && readOnly ? "The device is read-only" : !online ? "The device is offline" : "";
  async function submit(ev: Event) {
    ev.preventDefault();
    let args: Record<string, unknown> = {};
    for (const f of fields) {
      try { const v = fieldValue(f, vals[f.name]); if (v !== undefined) args[f.name] = v; }
      catch { setInline({ ok: false, error: `“${human(f.name)}”: not valid JSON` }); return; }
    }
    setBusy(true);
    try {
      const res = await run(id, a, args, { actions });
      if (res.cancelled) return;
      // the answer shows next to the button (e.g. whether a reset worked); a readout only there, the
      // others also in Output; the history still learns of a new reading
      setInline(res);
      // a check that refused: the action itself never ran, so nothing for Output or the history
      if (!res.refused) onRun(a, args, res, a.ui?.widget === "readout");
    } finally { setBusy(false); }
  }
  const set = (n: string, v: string | boolean | undefined) => setVals((x) => ({ ...x, [n]: v }));
  return (
    <form class={"act" + (access === "none" ? " off" : "")} data-action={a.name} onSubmit={submit}>
      <div class="ahead">
        <h3 title={a.name}>{a.ui?.label ?? human(a.name)}</h3>
        <span class="badges">
          {a.mutating && <span class="badge" title="Changes the instrument's settings or state">changes</span>}
          {access !== "normal" && <span class={"badge" + (access === "explicit" || access === "dashboard" ? " warn" : "")} title={ACCESS_HELP[access]}>{ACCESS_LABEL[access]}</span>}
        </span>
      </div>
      {a.description && <p class="mut desc">{a.description}</p>}
      {fields.length > 0 && (
        <div class="fields">
          {fields.map((f) => {
            const ui = (f.spec.ui ?? {}) as { unit?: string; step?: number; widget?: string };
            const label = human(f.spec.ui?.options_from ? f.name.replace(/_id$/, "") : ui.unit && f.name.toLowerCase().endsWith("_" + ui.unit.toLowerCase()) ? f.name.slice(0, -ui.unit.length - 1) : f.name) + (ui.unit ? ` (${ui.unit})` : "") + (f.required ? " *" : "");
            const v = vals[f.name];
            let input;
            if (Array.isArray(f.spec.enum)) input = <select value={(v as string) ?? ""} onChange={(e) => set(f.name, (e.target as HTMLSelectElement).value)}>{!f.required && f.spec.default === undefined && <option value="">—</option>}{f.spec.enum.map((o) => <option value={JSON.stringify(o)}>{String(o)}</option>)}</select>;
            else if (lists[f.name]) {
              const list = lists[f.name], cur = v === undefined ? "" : String(v);
              input = (
                <select value={cur} required={f.required} onChange={(e) => set(f.name, (e.target as HTMLSelectElement).value || undefined)}>
                  <option value="">{f.required ? "choose…" : "—"}</option>
                  {list.map((o) => <option value={o.value} title={o.value}>{o.label}</option>)}
                  {cur && !list.some((o) => o.value === cur) && <option value={cur}>{cur}</option>}
                </select>
              );
            } else if (f.spec.type === "boolean") input = <select value={v === undefined ? "" : String(v)} onChange={(e) => { const x = (e.target as HTMLSelectElement).value; set(f.name, x === "" ? undefined : x); }}><option value="">—</option><option value="true">yes</option><option value="false">no</option></select>;
            else if (f.spec.type === "number" || f.spec.type === "integer") {
              const slider = ui.widget === "slider" && f.spec.minimum != null && f.spec.maximum != null;
              input = (
                <span class="numfield">
                  {slider && <input type="range" min={f.spec.minimum} max={f.spec.maximum} step={ui.step ?? "any"} value={(v as string) ?? f.spec.minimum} onInput={(e) => set(f.name, (e.target as HTMLInputElement).value)} />}
                  <input type="number" inputMode="decimal" min={f.spec.minimum} max={f.spec.maximum} step={ui.step ?? (f.spec.type === "integer" ? 1 : "any")} value={(v as string) ?? ""} onInput={(e) => set(f.name, (e.target as HTMLInputElement).value)} />
                </span>
              );
            } else if (f.spec.type === "object" || f.spec.type === "array") input = <textarea rows={2} placeholder="JSON" value={(v as string) ?? ""} onInput={(e) => set(f.name, (e.target as HTMLTextAreaElement).value)} />;
            else input = <input type="text" value={(v as string) ?? ""} onInput={(e) => set(f.name, (e.target as HTMLInputElement).value)} />;
            return <label title={f.spec.description ?? ""} data-name={f.name} onFocusCapture={f.spec.ui?.options_from && online ? () => loadList(f) : undefined}>{label}{input}</label>;
          })}
        </div>
      )}
      <button type="submit" class={a.mutating ? "" : "primary"} disabled={busy || !!why} title={why}>{busy ? "Running…" : "Run"}</button>
      {why && access === "none" && <span class="mut small"> {why}</span>}
      {inline && <Result res={inline} />}
    </form>
  );
}

// -- SCPI console -------------------------------------------------------------------------------------
function Scpi({ id, readOnly, online }: { id: string; readOnly: boolean; online: boolean }) {
  const [lines, setLines] = useState<{ cmd: string; res?: CallResult; refused?: string }[]>([]);
  const [cmd, setCmd] = useState("");
  const [sending, setSending] = useState(false);
  const hist = useRef<string[]>([]), hi = useRef(0), box = useRef<HTMLDivElement>(null);
  const isQuery = (c: string) => c.split(";").every((p) => p.trim() && p.trim().split(/\s+/)[0].endsWith("?"));
  async function send(c: string) {
    if (!c) return;
    if (readOnly && !isQuery(c)) { setLines((l) => [...l, { cmd: c, refused: "refused: device is read-only (queries only)" }]); return; }
    hist.current.push(c); hi.current = hist.current.length;
    setSending(true);
    const res = await api.call(id, "scpi", { command: c }).finally(() => setSending(false));
    setLines((l) => [...l, { cmd: c, res }]);
    setTimeout(() => box.current && (box.current.scrollTop = box.current.scrollHeight), 0);
  }
  return (
    <section class="card" id="scpi">
      <details class="group"><summary>Advanced: SCPI console</summary>
        <div class="console mono" ref={box}>
          {lines.map((l) => <div><div>&gt; {l.cmd}</div>{l.refused ? <div class="bad">{l.refused}</div> : l.res && (l.res.ok ? <ContentItems items={l.res.content as ContentItem[]} /> : <div class="bad">{l.res.error}</div>)}</div>)}
        </div>
        <form class="row" onSubmit={(e) => { e.preventDefault(); const c = cmd.trim(); setCmd(""); send(c); }}>
          <input class="mono" style="flex:1;min-width:0" value={cmd} disabled={!online} placeholder="*IDN?   (↑/↓ history)" autoComplete="off" autoCapitalize="off" spellcheck={false}
            onInput={(e) => setCmd((e.target as HTMLInputElement).value)}
            onKeyDown={(e) => {
              if (e.key === "ArrowUp" && hi.current > 0) { setCmd(hist.current[--hi.current]); e.preventDefault(); }
              if (e.key === "ArrowDown") { hi.current = Math.min(hist.current.length, hi.current + 1); setCmd(hist.current[hi.current] ?? ""); e.preventDefault(); }
            }} />
          <button type="submit" disabled={!online || sending}>{sending ? "Sending…" : "Send"}</button>
          <button type="button" disabled={!online || sending} onClick={() => send("*IDN?")}>*IDN?</button>
          <button type="button" disabled={!online || sending} onClick={() => send(":SYSTem:ERRor?")}>:SYST:ERR?</button>
        </form>
        <p class="mut small">{!online ? "The device is offline. " : ""}Raw commands go straight to the instrument{readOnly ? "; read-only: queries (ending in ?) only" : ""}.</p>
      </details>
    </section>
  );
}

// -- measurement history -----------------------------------------------------------------------------
function History({ id }: { id: string }) {
  const [list, setList] = useState<HistoryEntry[] | null>(null);
  const [open, setOpen] = useState<(HistoryEntry & { content: ContentItem[] }) | null>(null);
  const [state, setState] = useState("");
  const view = useRef<HTMLDivElement>(null);
  useEffect(() => { api.history(id).then(setList, (e) => { setList([]); setState("Could not load the history: " + errText(e)); }); }, [id]);
  // the opened entry shows above the list: bring it into view (on a phone it may be screens above)
  useEffect(() => { if (open) view.current?.scrollIntoView({ behavior: "smooth", block: "start" }); }, [open]);
  function show(h: HistoryEntry) {
    setState("Loading…");
    api.historyItem(id, h.id).then((x) => { setOpen(x); setState(""); }, (e) => setState("Could not open it: " + errText(e)));
  }
  return (
    <section class="card" id="history">
      <h2>Measurement history</h2>
      <p class="mut small" style="margin-top:-6px">The last 100 results of reading actions, from the dashboard and from AI agents.</p>
      {state && <p class={state.startsWith("Could") ? "bad" : "mut"}>{state}</p>}
      {open && (
        <div class="histview" ref={view}>
          <div class="row"><b>{human(open.action)}</b><span class="mut small">{ago(open.ts)} · {callerText(open.caller)}{argsText(open.args) ? " · " + argsText(open.args) : ""}</span><button style="margin-left:auto" onClick={() => setOpen(null)}>Close</button></div>
          <ContentItems items={open.content} />
        </div>
      )}
      {!list ? <p class="mut">Loading…</p> : !list.length ? (!state && <p class="mut">Nothing yet: results of reading actions (measurements, pictures, screenshots) appear here.</p>) : (
        <div class="hist">
          {list.map((h) => (
            <button class="histitem" onClick={() => show(h)} title={new Date(h.ts).toLocaleString()}>
              {h.kind === "image" ? <img src={imageUrl(id, h.id)} alt="" loading="lazy" /> : <span class="pv mono">{h.preview}</span>}
              <span class="hmeta"><b>{human(h.action)}</b><span class="mut">{ago(h.ts)} · {callerText(h.caller)}</span></span>
            </button>
          ))}
        </div>
      )}
    </section>
  );
}

interface AppVersions { installed: { version_code: number; version_name: string }; latest: { version_code: number; version_name: string }; newer: boolean; last_attempt?: string; status?: string; note?: string }

/** The app on the instrument updates itself (dashboard only): app_update_check compares versions (also
 *  while read-only), app_update installs a newer one; Android's installer asks on the instrument's screen. */
function AppUpdate({ id, online, readOnly, remote, version }: { id: string; online: boolean; readOnly: boolean; remote: boolean; version: string | null }) {
  const [info, setInfo] = useState<AppVersions | null>(null);
  const [busy, setBusy] = useState<"" | "checking" | "installing">("");
  const [msg, setMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const versions = (res: CallResult) => (res.content?.find((c) => c.type === "json")?.data ?? null) as AppVersions | null;
  async function check() {
    setBusy("checking"); setMsg(null);
    const res = await api.call(id, "app_update_check", {}, { history: false });
    setBusy("");
    if (res.ok) setInfo(versions(res)); else setMsg({ ok: false, text: res.error ?? "error" });
  }
  async function install() {
    if (!info) return;
    const where = remote ? "on the instrument's screen or in the Remote screen" : "on the instrument's screen";
    if (!confirm(`Update the benchlink app from ${info.installed.version_name} to ${info.latest.version_name}?\n\n` +
      `The instrument downloads it, then Android's installer opens ${where}: tap Install there. ` +
      `The connection (and the remote screen) drops while Android replaces the app and comes back a few seconds later.`)) return;
    setBusy("installing"); setMsg(null);
    const res = await api.call(id, "app_update", {}, { history: false, timeoutMs: 180_000 });
    setBusy("");
    const v = versions(res);
    setMsg(res.ok ? { ok: true, text: (v?.status ? v.status + ". " : "") + (v?.note ?? "") } : { ok: false, text: res.error ?? "error" });
  }
  return (
    <section class="card" id="update" data-app-update>
      <h2>App update</h2>
      <p class="mut">Installed: {version ?? "unknown"}{info && <> · newest: {info.latest.version_name}{info.newer ? "" : " (up to date)"}</>}</p>
      {info?.last_attempt && <p class="mut">Last update: {info.last_attempt}</p>}
      <div class="row">
        <button disabled={!online || !!busy} onClick={check}>{busy === "checking" ? "Checking…" : "Check for update"}</button>
        {info?.newer && <button disabled={!online || readOnly || !!busy} onClick={install}>{busy === "installing" ? "Downloading…" : `Install ${info.latest.version_name}`}</button>}
        {msg?.ok && remote && <a class="btn" href={"/app/devices/" + encodeURIComponent(id) + "/screen"}>Open remote screen</a>}
      </div>
      {info?.newer && readOnly && <p class="mut">The device is read-only: switch that off (Manage) to install.</p>}
      {msg && <p class={msg.ok ? "ok" : "bad"}>{msg.text}</p>}
      {msg?.ok && <p class="mut">If the remote screen does not show Android's installer, tap Install on the instrument itself. After the update the device page shows the new version.</p>}
    </section>
  );
}

/** The newer of two telemetry samples (the live socket and the poll). */
function newest(a: DeviceSummary["telemetry_latest"], b: DeviceSummary["telemetry_latest"]): DeviceSummary["telemetry_latest"] {
  if (!a) return b;
  if (!b) return a;
  return a.t >= b.t ? a : b;
}
