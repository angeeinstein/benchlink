// Panels: reusable controls for the dashboard, built from what a device declares (traits, actions,
// UI hints, telemetry channels). The app (worker/app) loads this file as the module "virtual:panels"
// (worker/app/vite.config.ts): its device page shows every panel that fits a device, and a bench
// places panels and single elements of several devices on one page.
//
// A panel type is one `BLP.register({...})` entry below:
//   type      unique name, e.g. "power_output"
//   title     shown above the panel
//   where     ["device", "bench"] (default): where it is offered
//   covers    actions the panel already offers (the device page folds their generic forms away)
//   match(dev)            -> [{ key, title, params }] (empty: the panel does not fit this device)
//   render(dev, p, ctx)   -> HTMLElement
// `dev` is { id, csrf, online, read_only, actions, traits, telemetry, telemetry_latest?, last_alert? },
// `ctx` is { log(action, args, res) }.
//
// Everything goes through /dashboard/api/call: the same queue, access levels, read-only mode and
// audit log as the AI agents' calls. An action applies directly; the dashboard asks first only when
// the device marks it `confirm` (access levels are for AI agents, docs/DEVICE_MODEL.md section 4).

export const PANELS_CSS = `
.panels{display:flex;flex-direction:column;gap:14px}
.panel{border:1px solid var(--line);border-radius:10px;padding:12px 14px;background:var(--card)}
.panel .ph{display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin-bottom:10px}
.panel .ph h3{font-size:15px;margin:0}.panel .ph .grow{flex:1}
.panel .ph .prot:has([data-locked]){order:1;flex-basis:100%;display:flex;flex-wrap:wrap;align-items:center;gap:8px}.panel .guard{margin-top:8px}
.panel.job .jobtext{margin:0 0 10px}.panel.job .jobtext:empty,.panel.job .jobfacts:empty{display:none}.panel.job .jobfacts{margin-bottom:12px;flex-wrap:wrap}.panel.job .badge.run{border-color:var(--ok);color:var(--ok)}
.jobbar{height:10px;border-radius:5px;background:var(--line);overflow:hidden;margin:0 0 12px}.jobbar i{display:block;height:100%;background:var(--accent);transition:width .5s}
.panel.job .fields{margin-bottom:10px}.panel.job details{margin:8px 0}.panel.job h4{margin:14px 0 6px;font-size:14px}
.jobrow{display:flex;align-items:center;gap:10px;flex-wrap:wrap;padding:7px 0;border-top:1px solid var(--line)}.jobrow button{margin-left:auto}
.tablebox{overflow:auto;max-height:320px;margin:8px 0}.tablebox table{border-collapse:collapse;font-size:13px}.tablebox th,.tablebox td{padding:3px 12px 3px 0;text-align:right;white-space:nowrap}
.panel .pmsg{font-size:12px;min-height:1.2em}
.panel .pmsg.bad{color:var(--bad)}
.panel.off .sp,.panel.off .sw{opacity:.5}
.pw-out+.pw-out{border-top:1px solid var(--line);margin-top:12px;padding-top:12px}
.pw-top{display:flex;align-items:center;gap:18px;flex-wrap:wrap;margin-bottom:12px}
.pw-meas{display:flex;gap:18px;flex-wrap:wrap}
.ro{display:flex;flex-direction:column;min-width:6.5em}
.ro b{font:600 30px/1.1 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-variant-numeric:tabular-nums;letter-spacing:-.02em}
.ro b small{font-size:15px;font-weight:500;margin-left:3px;color:var(--mut)}
.ro span{font-size:11px;color:var(--mut);text-transform:uppercase;letter-spacing:.05em}
.ro.hot b{color:var(--warn)}
.lv-body{display:flex;gap:18px;align-items:center;flex-wrap:wrap}
.lv-svg{width:180px;height:180px;flex:none}
.lv-ring{fill:var(--bg);stroke:var(--line);stroke-width:1.5}
.lv-target{fill:none;stroke:var(--mut);stroke-width:1;stroke-dasharray:3 3}
.lv-cross{stroke:var(--line);stroke-width:1}
.lv-bubble{fill:var(--warn);opacity:.85;transition:cx .3s,cy .3s}
.lv-bubble.ok{fill:var(--ok)}
.lv-ros{display:flex;flex-direction:column;gap:8px}
.lv-btns{display:flex;gap:8px;margin-top:10px;flex-wrap:wrap}
.mic-row{display:flex;gap:8px;align-items:center}
.mic-row label{display:flex;gap:6px;align-items:center;margin:0}
.mic-out audio.rec{width:100%;max-width:520px;display:block;margin:8px 0}
.mic-spec{display:block;max-width:100%;image-rendering:pixelated;border-radius:6px;background:#000}
.mode{font:600 12px/1 system-ui,sans-serif;padding:4px 8px;border-radius:5px;border:1px solid var(--line);color:var(--mut)}
.mode.CV{border-color:var(--ok);color:var(--ok)}.mode.CC{border-color:var(--warn);color:var(--warn)}
.sw{position:relative;width:104px;height:46px;border-radius:23px;border:1px solid var(--line);background:var(--bg);padding:0;cursor:pointer;flex:none;transition:background .15s}
.sw .sw-k{position:absolute;top:4px;left:4px;width:36px;height:36px;border-radius:50%;background:var(--mut);transition:left .15s,background .15s}
.sw .sw-t{position:absolute;top:0;bottom:0;right:14px;display:flex;align-items:center;font-weight:700;letter-spacing:.06em;color:var(--mut)}
.sw[aria-checked=true]{background:var(--ok);border-color:var(--ok)}
.sw[aria-checked=true] .sw-k{left:62px;background:#fff}
.sw[aria-checked=true] .sw-t{left:14px;right:auto;color:#fff}
.sw.busy{opacity:.7;cursor:progress}
.sps{display:grid;grid-template-columns:repeat(auto-fit,minmax(240px,1fr));gap:12px}
.sp{border:1px solid var(--line);border-radius:8px;padding:8px 10px;background:var(--bg)}
.sp-head{display:flex;align-items:center;gap:6px;font-size:12px;color:var(--mut)}
.sp-head .sp-label{font-weight:600;text-transform:uppercase;letter-spacing:.05em}.sp-head .grow{flex:1}
.sp-style{padding:0 8px;font-size:12px;line-height:22px}
.sp-value{display:flex;align-items:baseline;gap:4px;margin:2px 0 4px}
.sp-num{font:600 28px/1.15 ui-monospace,SFMono-Regular,Menlo,Consolas,monospace!important;width:6.5ch;min-width:0;border:1px solid transparent!important;background:transparent!important;padding:0 2px!important;font-variant-numeric:tabular-nums;-moz-appearance:textfield;appearance:textfield}
.sp-num::-webkit-outer-spin-button,.sp-num::-webkit-inner-spin-button{-webkit-appearance:none;margin:0}
.sp-num:hover,.sp-num:focus{border-color:var(--line)!important;outline:none}
@supports (field-sizing:content){.sp-num{width:auto;field-sizing:content;min-width:2ch}}
.sp-unit{font-size:15px;color:var(--mut);flex:1}
.sp.pending .sp-num{color:var(--accent)}
.sp-set{display:none;padding:2px 10px}.sp.pending .sp-set{display:inline-block}
.sp-ctl{display:flex;align-items:center;gap:6px}
.sp-ctl .sp-range{flex:1;min-width:0;height:28px;padding:0;accent-color:var(--accent);cursor:pointer}
.sp.unknown .sp-range,.sp.unknown .knob{opacity:.35}
.sp-step{width:34px;height:34px;padding:0;font-size:18px;line-height:1;flex:none}
.sp-scale{display:flex;justify-content:space-between;font-size:11px;color:var(--mut);margin-top:2px}
.sp .knob{display:none;flex:1;justify-content:center}
.sp.knobs .knob{display:flex}.sp.knobs .sp-range{display:none}
.knob svg{width:100%;max-width:92px;height:auto;aspect-ratio:1;cursor:ns-resize;touch-action:none;outline:none}
.sp.knobs .knob{min-width:0}
.knob svg:focus-visible{outline:2px solid var(--accent);border-radius:50%}
.panel.picp{display:flex;flex-direction:column;height:100%}
.pic{flex:1;min-height:120px;background:#000;border-radius:8px;display:flex;align-items:center;justify-content:center;overflow:hidden}
.pic img{width:100%;height:100%;object-fit:contain;display:block}.pic img[hidden]{display:none}.pic .mut{color:#aaa}
.picbar{display:flex;gap:6px;align-items:center;flex-wrap:wrap;margin-top:8px}
.panel.ros{display:flex;flex-wrap:wrap;gap:8px 18px;align-content:flex-start}
.panel.actp .desc{font-size:12px;margin:0 0 6px;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.panel.actp .fields{display:flex;flex-wrap:wrap;gap:8px;align-items:end;margin:4px 0}
.panel.actp .fields label{display:flex;flex-direction:column;font-size:12px;color:var(--mut);gap:2px}
.actres{margin-top:8px;font-size:12px}.actres pre{white-space:pre-wrap;overflow-wrap:anywhere;margin:4px 0;max-height:220px;overflow:auto}
.actres img{max-width:100%;border-radius:6px}
.pv{width:120px;height:72px;border-radius:6px;background:var(--bg);border:1px solid var(--line);position:relative;overflow:hidden;flex:none}
.pv svg{width:100%;height:100%;display:block}
.pv-img img{width:100%;height:100%;object-fit:cover;display:block;background:#000}
.pv .pv-dark{fill:#111}.pv .pv-trace{fill:none;stroke:#f5d000;stroke-width:2}.pv .pv-line{fill:none;stroke:#ddd;stroke-width:2.5}
.pv .pv-axis{fill:none;stroke:var(--line);stroke-width:1.5}.pv .pv-curve{fill:none;stroke:var(--accent);stroke-width:2}
.pv .pv-on{fill:var(--ok)}.pv .pv-knob{fill:#fff}.pv .pv-ontext{fill:#fff;font:700 13px system-ui,sans-serif}
.pv .pv-track{fill:var(--line)}.pv .pv-fill{fill:var(--accent)}
.pv .pv-num,.pv .pv-big,.pv .pv-mid{fill:var(--fg);font:600 18px ui-monospace,Menlo,Consolas,monospace}.pv .pv-big{font-size:22px}.pv .pv-mid{font-size:15px}.pv .pv-unit{font-size:13px;fill:var(--mut)}
.pv .pv-arc{fill:none;stroke:var(--line);stroke-width:5;stroke-linecap:round}.pv .pv-arcfill{fill:none;stroke:var(--accent);stroke-width:5;stroke-linecap:round}
.pv .pv-body{fill:var(--card);stroke:var(--line)}.pv .pv-ptr{stroke:var(--fg);stroke-width:3;stroke-linecap:round}
.pv .pv-btn{fill:var(--card);stroke:var(--line)}.pv-btnlabel{position:absolute;left:22px;right:22px;top:25px;text-align:center;font-size:12px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.panel.valp .ro b{font-size:34px}
.panel.pwsw .pw-top{margin-bottom:6px}
.panel.pwsp .sp{border:0;background:none;padding:0}
.knob .k-track{stroke:var(--line)}.knob .k-val{stroke:var(--accent)}.knob .k-body{fill:var(--card);stroke:var(--line)}.knob .k-ptr{stroke:var(--fg)}
`;

export const PANELS_JS = String.raw`
const BLP = (() => {
  const el = (tag, attrs = {}, ...kids) => {
    const n = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs)) {
      if (k === "class") n.className = v; else if (k.startsWith("on")) n.addEventListener(k.slice(2), v); else if (v !== false && v != null) n.setAttribute(k, v === true ? "" : v);
    }
    for (const k of kids) if (k != null && k !== false) n.append(k instanceof Node ? k : document.createTextNode(String(k)));
    return n;
  };
  const svgEl = (tag, attrs = {}) => { const n = document.createElementNS("http://www.w3.org/2000/svg", tag); for (const k in attrs) n.setAttribute(k, attrs[k]); return n; };
  const byName = (dev) => Object.fromEntries((dev.actions || []).map((a) => [a.name, a]));
  // decimal places of a step as written (0.25 -> 2, 0.05 -> 2, 1.5 -> 1, 1e-7 -> 7), so rounding to
  // the step keeps every value the device declared
  const decimals = (step) => {
    if (!step || !isFinite(step)) return 0;
    const [mant, exp] = String(step).toLowerCase().split("e");
    const frac = (mant.split(".")[1] || "").length;
    return Math.min(12, Math.max(0, frac - (exp ? Number(exp) : 0)));
  };
  const clamp = (v, lo, hi) => Math.min(hi, Math.max(lo, v));
  // nearest multiple of step within [lo, hi]; a limit off the step grid (5.006 with step 0.01)
  // gives the last step inside it (5.00), never one above it
  const snap = (x, lo, hi, step) => {
    const dec = decimals(step), eps = 1e-9;
    let n = Math.round(clamp(x, lo, hi) / step);
    if (n * step > hi + eps * step) n = Math.floor(hi / step + eps);
    if (n * step < lo - eps * step) n = Math.ceil(lo / step - eps);
    return Number((n * step).toFixed(dec));
  };
  // dec "auto": whole numbers as they are (e.g. an on/off channel), others with 4 significant digits
  const fmt = (v, dec) => {
    if (v == null || !isFinite(v)) return "–";
    if (dec !== "auto") return Number(v).toFixed(dec);
    if (Number.isInteger(v)) return String(v);
    const a = Math.abs(v);
    return a < 1e-3 || a >= 1e6 ? v.toExponential(3) : String(Number(v.toPrecision(4)));
  };

  // Never throws: errors come back as a failed result.
  async function call(dev, action, args, opts = {}) {
    let resp;
    try {
      resp = await fetch("/dashboard/api/call", {
        method: "POST",
        headers: { "Content-Type": "application/json", "X-CSRF-Token": dev.csrf },
        body: JSON.stringify({ device_id: dev.id, action, args: args || {}, history: opts.history !== false, confirmed: opts.confirmed === true, ...(opts.timeout_ms ? { timeout_ms: opts.timeout_ms } : {}) }),
      });
    } catch (err) { return { ok: false, error: "network error: " + err, content: [], duration_ms: 0 }; }
    if (resp.status === 401 || resp.status === 403) return { ok: false, auth: true, error: "not logged in or session expired: reload the page", content: [], duration_ms: 0 };
    try { return await resp.json(); } catch { return { ok: false, error: "unexpected answer from the server (HTTP " + resp.status + ")", content: [], duration_ms: 0 }; }
  }
  const jsonOf = (res) => { const j = (res.content || []).find((c) => c.type === "json"); return j ? j.data : null; };

  /** What a device's check says, for the question: its texts, else the text in its data, else the data. */
  function checkText(res) {
    const texts = (res.content || []).filter((c) => c.type === "text").map((c) => c.text.trim()).filter(Boolean);
    const d = jsonOf(res);
    if (texts.length) return texts.join("\n");
    if (d && typeof d === "object") return ["text", "message", "summary"].map((k) => d[k]).find((t) => typeof t === "string" && t) || JSON.stringify(d, null, 1).slice(0, 1500);
    return d == null ? "" : String(d);
  }
  /**
   * Asks before an action that the device marks confirm, or that names a check_action (PROTOCOL.md 3.1):
   * the device's check runs first with the same arguments and its text is in the question. Returns null
   * to go ahead, else the result to show: cancelled, or the check's refusal (then nothing was started).
   */
  async function ask(dev, spec, args, label) {
    if (!spec || !(spec.confirm || spec.check_action)) return null;
    const refused = (error) => ({ ok: false, error, content: [], duration_ms: 0 });
    const lines = Object.entries(args || {}).map(([k, v]) => human(k) + ": " + (typeof v === "object" ? JSON.stringify(v) : v)).join("\n");
    const check = spec.check_action && byName(dev)[spec.check_action];
    let said = "";
    if (check) {
      const known = (check.input_schema && check.input_schema.properties) || {};
      const res = await call(dev, check.name, Object.fromEntries(Object.entries(args || {}).filter(([k]) => k in known)), { history: false });
      if (!res.ok) return { ...res, error: res.error || "the check failed, nothing was started", refused: true };
      said = checkText(res);
      const d = jsonOf(res);
      if (d && d.ok === false) return { ...refused(said || "the device's check says no"), refused: true };
    }
    const question = label + "?" + (said || lines ? "\n\n" + (said || lines) : "");
    return confirm(question) ? null : { ...refused("cancelled"), cancelled: true };
  }

  /**
   * The choices for an argument with ui.options_from (PROTOCOL.md 3.1): the entries that a reading action
   * of the device lists. Null when they cannot be read: the form then keeps its text field. Forms that
   * ask for the same list within a few seconds share one request.
   */
  const lists = new Map(); // device id + action -> { at, promise }
  async function options(dev, spec) {
    const from = spec && spec.ui && spec.ui.options_from;
    if (!from || typeof from !== "object" || Array.isArray(spec.enum)) return null;
    const src = byName(dev)[from.action];
    if (!src || src.mutating || (src.access || "normal") === "none" || !dev.online) return null;
    const key = dev.id + " " + src.name, known = lists.get(key);
    let promise = known && Date.now() - known.at < 5000 ? known.promise : null;
    if (!promise) lists.set(key, { at: Date.now(), promise: (promise = call(dev, src.name, {}, { history: false })) });
    const res = await promise;
    if (!res.ok) { lists.delete(key); return null; }
    const data = jsonOf(res), items = from.items ? data && data[from.items] : data;
    if (!Array.isArray(items)) return null;
    const out = [];
    for (const it of items.slice(0, 200)) {
      const v = it && typeof it === "object" ? it[from.value || "id"] : it;
      if (typeof v !== "string" && typeof v !== "number") continue;
      const l = it && typeof it === "object" ? it[from.label || from.value || "id"] : it;
      out.push({ value: String(v), label: l == null || l === "" ? String(v) : String(l) });
    }
    return out;
  }

  // Runs an action the way a person in the dashboard does, who may use everything the device offers:
  // asks first only when the device wants it (ask).
  async function run(dev, action, args, opts = {}) {
    const spec = byName(dev)[action];
    // a trait's own check is run first, also when the action does not name it
    const no = await ask(dev, spec && opts.check && !spec.check_action && byName(dev)[opts.check] ? { ...spec, check_action: opts.check } : spec, args, opts.label || "Run " + (opts.what || action));
    if (no) return no;
    return call(dev, action, args, { history: opts.history, timeout_ms: opts.timeout_ms });
  }

  // -- live state (PROTOCOL.md section 3.12): one WebSocket per device with something on the page brings
  // its state when it changes and, while something shows its values, each new sample (the device then
  // sends 4 a second). Only while the tab is visible. A device whose socket is not open (yet) is polled
  // every 2 s; the others are read again every 30 s, should a message ever be missed.
  const TICK_MS = 2000, SAFETY_MS = 30000;
  const LIVE_FULL = 4000; // close code: too many pages watch this device (worker/src/hub.ts)
  const subs = new Map(); // device id -> Set of { cb, owner, alive, unstream }: state subscriptions
  const streams = new Map(); // device id -> { ws, cbs (values), fresh, stateAt, retry, timer, values }
  const lastSeen = new Map(); // device id -> newest summary (state and newest sample)
  let ticker = null, lastPoll = 0, polling = false, pageCsrf = "";

  function newer(a, b) { return a && (!b || a.t > b.t) ? a : b; }
  function tell(id) {
    const d = lastSeen.get(id);
    if (d) for (const s of [...(subs.get(id) || [])]) {
      if (s.owner && !s.owner.isConnected) continue; // ended by the next tick
      try { s.cb(d); } catch (err) { console.error(err); }
    }
  }
  function endSub(id, s) {
    const set = subs.get(id);
    if (set) { set.delete(s); if (!set.size) subs.delete(id); }
    if (s.unstream) { s.unstream(); s.unstream = null; }
    closeIfUnused(id);
  }
  function tick() {
    // a subscription tied to an element ends once the element has left the page, one with its own
    // rule (alive) once that says so
    for (const [id, set] of [...subs]) for (const s of [...set]) if ((s.owner && !s.owner.isConnected) || (s.alive && !s.alive())) endSub(id, s);
    if (!subs.size) { clearInterval(ticker); ticker = null; return; }
    if (document.visibilityState !== "visible") return;
    const stale = [...subs.keys()].some((id) => !(streams.get(id) || {}).fresh);
    if (stale || Date.now() - lastPoll > SAFETY_MS) poll();
  }
  async function poll() {
    if (polling || document.visibilityState !== "visible" || !subs.size) return;
    polling = true;
    const t0 = lastPoll = Date.now();
    try {
      const ids = [...subs.keys()];
      const r = await fetch("/dashboard/api/devices" + (ids.length === 1 ? "?id=" + encodeURIComponent(ids[0]) : ""));
      if (!r.ok) return;
      for (const d of await r.json()) {
        const st = streams.get(d.id), prev = lastSeen.get(d.id);
        // what the socket brought while this request was under way is newer: kept, not stepped back
        if (st && st.fresh && st.stateAt >= t0) continue;
        d.telemetry_latest = newer(prev && prev.telemetry_latest, d.telemetry_latest);
        lastSeen.set(d.id, { ...prev, ...d });
        tell(d.id);
      }
    } catch {} finally { polling = false; }
  }
  // cb(device summary) when the device's state changes; owner: an element whose removal ends it; alive:
  // asked every 2 s, false ends it. With dev (a panel that shows the device's values): also on every new
  // sample. Returns the stop.
  function live(id, cb, owner, dev, alive) {
    if (dev && dev.csrf) pageCsrf = dev.csrf;
    if (!subs.has(id)) subs.set(id, new Set());
    const s = { cb, owner, alive, unstream: null };
    subs.get(id).add(s);
    if (!ticker) ticker = setInterval(tick, TICK_MS);
    if (dev) s.unstream = stream(dev, (t) => {
      if (owner && !owner.isConnected) return;
      const d = lastSeen.get(id);
      if (!d) return; // the state comes first (online, alerts, ...)
      cb(d);
    });
    else openStream(id);
    // joined while the socket is open: what is known, as nothing may change for a while
    if ((streams.get(id) || {}).fresh) setTimeout(() => { if (subs.has(id) && subs.get(id).has(s) && lastSeen.has(id)) try { cb(lastSeen.get(id)); } catch (err) { console.error(err); } }, 0);
    return () => endSub(id, s);
  }
  // cb({ t, values }) on every new sample; returns the stop
  function stream(dev, cb) {
    if (dev.csrf) pageCsrf = dev.csrf;
    const st = streamOf(dev.id);
    st.cbs.add(cb);
    openStream(dev.id);
    return () => { st.cbs.delete(cb); closeIfUnused(dev.id); };
  }
  function streamOf(id) {
    if (!streams.has(id)) streams.set(id, { ws: null, cbs: new Set(), fresh: false, stateAt: 0, retry: 0, timer: null, values: false });
    return streams.get(id);
  }
  function closeIfUnused(id) {
    const st = streams.get(id);
    if (!st) return;
    if (!st.cbs.size && !subs.has(id)) { endStream(st); streams.delete(id); lastSeen.delete(id); } // nothing old to show when it is watched again
    else sayValues(st);
  }
  // the page shows the device's values, or no longer: the hub sends samples only while it does
  function sayValues(st) {
    const want = st.cbs.size > 0;
    if (!st.ws || st.ws.readyState !== 1 || st.values === want) return;
    st.values = want;
    try { st.ws.send(JSON.stringify({ type: "watch", values: want })); } catch {}
  }
  function openStream(id) {
    const st = streamOf(id);
    if (!streamVisListener) { streamVisListener = true; document.addEventListener("visibilitychange", onStreamVisibility); }
    if (st.ws) { sayValues(st); return; }
    if (st.timer || !pageCsrf || document.visibilityState !== "visible" || typeof WebSocket === "undefined") return;
    let ws;
    st.values = st.cbs.size > 0;
    try {
      ws = new WebSocket((location.protocol === "https:" ? "wss://" : "ws://") + location.host + "/dashboard/api/device/" + encodeURIComponent(id) + "/live?csrf=" + encodeURIComponent(pageCsrf) + (st.values ? "" : "&values=0"));
    } catch { return; }
    st.ws = ws;
    ws.onopen = () => sayValues(st); // it may have changed while the socket opened
    ws.onmessage = (e) => {
      if (st.ws !== ws) return;
      let m = null;
      try { m = JSON.parse(e.data); } catch {}
      if (!m) return;
      const prev = lastSeen.get(id);
      if (m.type === "state") {
        const { type, ...state } = m;
        st.retry = 0; st.fresh = true; st.stateAt = Date.now();
        lastSeen.set(id, { id, ...prev, ...state, telemetry_latest: newer(prev && prev.telemetry_latest, state.telemetry_latest) });
        tell(id);
      } else if (m.type === "telemetry" && m.values) {
        const t = { t: m.t, values: m.values };
        if (prev) prev.telemetry_latest = newer(t, prev.telemetry_latest);
        for (const cb of [...st.cbs]) { try { cb(t); } catch (err) { console.error(err); } }
      }
    };
    ws.onclose = (e) => {
      if (st.ws !== ws) return;
      st.ws = null; st.fresh = false;
      if ((!st.cbs.size && !subs.has(id)) || document.visibilityState !== "visible") return;
      // again a little later (signed out, the hub restarted, ...); the poll goes on meanwhile. Closed
      // because too many pages watch (LIVE_FULL): a minute of polling first, so pages do not evict each other
      const wait = e && e.code === LIVE_FULL ? 60000 : Math.min(60000, 2000 * 2 ** st.retry++);
      st.timer = setTimeout(() => { st.timer = null; if (streams.get(id) === st) openStream(id); }, wait);
    };
  }
  function endStream(st) {
    if (st.timer) { clearTimeout(st.timer); st.timer = null; }
    const ws = st.ws;
    st.ws = null; st.fresh = false;
    if (ws) { try { ws.close(1000, "bye"); } catch {} }
  }
  // a hidden tab watches nothing: the device goes back to its normal rate
  let streamVisListener = false;
  function onStreamVisibility() {
    const on = document.visibilityState === "visible";
    for (const [id, st] of streams) { if (on) openStream(id); else endStream(st); }
    if (on) poll();
  }

  // -- widgets ----------------------------------------------------------------------------------
  // Big on/off switch. onChange(v) returns a promise; the switch shows the device's answer via set().
  function onOff(o) {
    let value = null, busy = false, disabled = false;
    const node = el("button", { type: "button", class: "sw", role: "switch", "aria-checked": "false", title: o.title || "" }, el("span", { class: "sw-k" }), el("span", { class: "sw-t" }, "OFF"));
    const show = () => {
      node.setAttribute("aria-checked", value ? "true" : "false");
      node.querySelector(".sw-t").textContent = value == null ? "–" : value ? "ON" : "OFF";
      node.classList.toggle("busy", busy);
      // state not known yet (no answer from the device): nothing to switch from
      node.disabled = disabled || value == null;
      if (!disabled) node.title = value == null ? "the device's state is not known (yet)" : o.title || "";
    };
    node.addEventListener("click", async () => {
      if (busy || disabled || value == null) return;
      busy = true; show();
      try { await o.onChange(!value); } finally { busy = false; show(); }
    });
    show();
    return { node, set(v) { value = v == null ? null : !!v; show(); }, disable(d, why) { disabled = !!d; node.title = d ? why || "" : o.title || ""; show(); }, get busy() { return busy; } };
  }

  // Rotary knob (SVG): drag up/down (Shift: fine), arrow keys, Page Up/Down.
  function knob(o) {
    const A0 = -135, A1 = 135, R = 38, C = 46;
    const pt = (deg, r) => { const a = (deg * Math.PI) / 180; return (C + r * Math.sin(a)).toFixed(2) + " " + (C - r * Math.cos(a)).toFixed(2); };
    const arc = (d0, d1) => "M " + pt(d0, R) + " A " + R + " " + R + " 0 " + (d1 - d0 > 180 ? 1 : 0) + " 1 " + pt(d1, R);
    const svg = svgEl("svg", { viewBox: "0 0 92 92", role: "slider", tabindex: "0", "aria-label": o.label || "" });
    svg.append(svgEl("path", { class: "k-track", d: arc(A0, A1), fill: "none", "stroke-width": 6, "stroke-linecap": "round" }));
    const val = svgEl("path", { class: "k-val", fill: "none", "stroke-width": 6, "stroke-linecap": "round" });
    svg.append(val, svgEl("circle", { class: "k-body", cx: C, cy: C, r: 27, "stroke-width": 1.5 }));
    const ptr = svgEl("line", { class: "k-ptr", "stroke-width": 3, "stroke-linecap": "round" });
    svg.append(ptr);
    let v = o.min, hi = o.max;
    function show() {
      const f = hi > o.min ? (clamp(v, o.min, hi) - o.min) / (hi - o.min) : 0;
      const deg = A0 + f * (A1 - A0);
      val.setAttribute("d", f > 0.001 ? arc(A0, deg) : "");
      const [x1, y1] = pt(deg, 10).split(" "), [x2, y2] = pt(deg, 23).split(" ");
      ptr.setAttribute("x1", x1); ptr.setAttribute("y1", y1); ptr.setAttribute("x2", x2); ptr.setAttribute("y2", y2);
      svg.setAttribute("aria-valuenow", String(v)); svg.setAttribute("aria-valuemin", String(o.min)); svg.setAttribute("aria-valuemax", String(hi));
    }
    let drag = null;
    svg.addEventListener("pointerdown", (ev) => { if (o.disabled()) return; svg.setPointerCapture(ev.pointerId); svg.focus(); drag = { y: ev.clientY, v }; ev.preventDefault(); });
    svg.addEventListener("pointermove", (ev) => {
      if (!drag) return;
      const span = hi - o.min, dy = drag.y - ev.clientY;
      o.onInput(drag.v + (dy / 220) * span * (ev.shiftKey ? 0.1 : 1));
    });
    const end = () => { if (drag) { drag = null; o.onCommit(); } };
    svg.addEventListener("pointerup", end); svg.addEventListener("pointercancel", end);
    svg.addEventListener("keydown", (ev) => {
      const n = { ArrowUp: 1, ArrowRight: 1, ArrowDown: -1, ArrowLeft: -1, PageUp: 10, PageDown: -10 }[ev.key];
      if (!n || o.disabled()) return;
      ev.preventDefault(); o.onStep(n);
    });
    show();
    return { node: el("div", { class: "knob" }, svg), set(x) { v = x; show(); }, setMax(m) { hi = m; show(); } };
  }

  // Setpoint: big editable value, long slider or knob, -/+ buttons, mouse wheel and arrow keys.
  // A slider is applied when released, the value field with Enter (Esc reverts), buttons, wheel and
  // knob after a short pause. While a value is being sent, newer changes wait and follow it.
  function setpoint(o) {
    // base: where the steps start (1, 3, 5, ... from a minimum of 1), as the range input counts; default 0
    const step = o.step || 1, base = o.base || 0, dec = Math.max(decimals(step), decimals(base)), unit = o.unit || "";
    let applied = o.value ?? null, local = applied, top = o.limit != null ? Math.min(o.max, o.limit) : o.max;
    let dirty = false, busy = false, again = false, timer = null, disabled = false, why = "";
    const round = (x) => Number((base + snap(x - base, o.min - base, top - base, step)).toFixed(dec));
    const num = el("input", { type: "number", class: "sp-num", step, min: o.min, max: top, inputmode: "decimal", "aria-label": o.label + (unit ? " (" + unit + ")" : "") });
    const range = el("input", { type: "range", class: "sp-range", min: o.min, max: top, step, "aria-label": o.label });
    const minus = el("button", { type: "button", class: "sp-step", title: "−" + step + " " + unit + " (Shift: ×10)" }, "−");
    const plus = el("button", { type: "button", class: "sp-step", title: "+" + step + " " + unit + " (Shift: ×10)" }, "+");
    const setBtn = el("button", { type: "button", class: "sp-set primary", title: "Send this value (Enter)" }, "Set");
    const state = el("span", { class: "sp-state" });
    const styleKey = o.styleKey ? "blp.style." + o.styleKey : null;
    const styleBtn = el("button", { type: "button", class: "sp-style", title: "Show this setpoint as a knob or as a slider" }, "Knob");
    const hiLbl = el("span");
    const kn = knob({ min: o.min, max: top, label: o.label, disabled: () => disabled || local == null, onInput: (x) => change(x, -1), onCommit: () => schedule(0), onStep: (n) => by(n * step, 500) });
    const node = el("div", { class: "sp" },
      el("div", { class: "sp-head" }, el("span", { class: "sp-label" }, o.label), state, el("span", { class: "grow" }), styleBtn),
      el("div", { class: "sp-value" }, num, el("span", { class: "sp-unit" }, unit), setBtn),
      el("div", { class: "sp-ctl" }, minus, range, kn.node, plus),
      el("div", { class: "sp-scale" }, el("span", {}, fmt(o.min, dec) + " " + unit), hiLbl));
    function show() {
      if (document.activeElement !== num || !dirty) num.value = local == null ? "" : fmt(local, dec);
      // not known (yet): no position to show, and nothing to step from; a value can be typed or dragged to
      const unknown = local == null;
      range.value = String(unknown ? o.min : local); kn.set(unknown ? o.min : local);
      node.classList.toggle("unknown", unknown);
      node.classList.toggle("pending", dirty && local !== applied);
      for (const x of [num, range, setBtn]) x.disabled = disabled;
      for (const x of [minus, plus]) x.disabled = disabled || unknown;
      node.title = disabled ? why : unknown ? "the current value is not known: type a value, or drag the slider to one" : "";
      hiLbl.textContent = fmt(top, dec) + " " + unit + (o.limit != null && o.limit < o.max ? " (limit)" : "");
      hiLbl.title = o.limit != null && o.limit < o.max ? "hard limit set in the device; the device refuses anything above it" : "";
    }
    // a step from the current value; without one there is nothing to step from
    function by(d, delay) { if (local != null) change(local + d, delay); }
    // value changed by the person: send after "delay" ms, or with -1 only on release, Enter or Set
    function change(x, delay) {
      if (disabled || x == null || !isFinite(x)) return;
      local = round(x); dirty = true; show();
      // -1 (slider or knob held, value typed): a pending -/+ or wheel change must not send it early
      // (nor a resend queued while an earlier value was on its way)
      if (delay >= 0) schedule(delay); else { clearTimeout(timer); again = false; }
    }
    function schedule(delay) { clearTimeout(timer); timer = setTimeout(commit, delay); }
    async function commit() {
      clearTimeout(timer);
      if (!dirty || local == null) return;
      // while a value is on its way, any newer one follows it, even the value applied before
      if (busy) { again = true; return; }
      if (local === applied) { dirty = false; show(); return; }
      busy = true; dirty = false; state.textContent = "sending…";
      const target = local;
      try { await o.onCommit(target); } catch {} // the panel shows the error
      busy = false;
      state.textContent = "";
      // Not changed meanwhile: show what the device applied (it may have adjusted the value; after
      // an error that is the old value). A newer value entered meanwhile is kept, and sent below
      // if it was already submitted, even when this one failed.
      if (!dirty) local = applied;
      show();
      if (again) { again = false; if (dirty) commit(); }
    }
    range.addEventListener("input", () => change(Number(range.value), -1));
    range.addEventListener("change", () => schedule(0));
    // typing switches to manual entry: a pending -/+ or wheel change must not send the unfinished value
    num.addEventListener("input", () => { clearTimeout(timer); again = false; if (num.value !== "") { local = round(Number(num.value)); dirty = true; range.value = String(local); kn.set(local); node.classList.toggle("pending", local !== applied); } });
    num.addEventListener("keydown", (ev) => {
      if (ev.key === "Enter") { ev.preventDefault(); if (num.value !== "") { change(Number(num.value), 0); num.value = fmt(local, dec); } }
      else if (ev.key === "Escape") { local = applied; dirty = false; num.blur(); show(); }
      else if (ev.key === "ArrowUp" || ev.key === "ArrowDown") { ev.preventDefault(); if (local != null) { by((ev.key === "ArrowUp" ? 1 : -1) * step * (ev.shiftKey ? 10 : 1), 600); num.value = fmt(local, dec); } }
    });
    num.addEventListener("blur", () => { if (!busy) show(); });
    setBtn.addEventListener("click", () => schedule(0));
    for (const [b, s] of [[minus, -1], [plus, 1]]) b.addEventListener("click", (ev) => by(s * step * (ev.shiftKey ? 10 : 1), 500));
    node.addEventListener("wheel", (ev) => {
      if (disabled || !(ev.target === num || ev.target.closest(".knob") || ev.target === range)) return;
      ev.preventDefault();
      by((ev.deltaY < 0 ? 1 : -1) * step * (ev.shiftKey ? 10 : 1), 600);
    }, { passive: false });
    // slider or knob: o.style (a bench element, saved with the bench through o.onStyle) or, on the
    // device page, the person's last choice in this browser
    const setStyle = (k) => { node.classList.toggle("knobs", k); styleBtn.textContent = k ? "◎ → ═ Slider" : "═ → ◎ Knob"; styleBtn.title = k ? "Show a slider instead" : "Show a knob instead"; };
    styleBtn.addEventListener("click", () => {
      const k = !node.classList.contains("knobs"); setStyle(k);
      if (o.onStyle) o.onStyle(k ? "knob" : "slider");
      else if (styleKey) try { localStorage.setItem(styleKey, k ? "knob" : "slider"); } catch {}
    });
    if (o.style) setStyle(o.style === "knob");
    else try { setStyle(styleKey ? localStorage.getItem(styleKey) === "knob" : false); } catch { setStyle(false); }
    if (o.fixedStyle) styleBtn.style.display = "none"; // [hidden] loses against the buttons' display rule
    show();
    return {
      node,
      // the device's value: shown unless the person is changing it right now
      // (null: the device does not know it (any more); undefined: nothing new)
      set(v) { if (v === undefined || (v !== null && !isFinite(v))) return; applied = v === null ? null : round(v); if (!dirty && !busy) local = applied; show(); },
      setLimit(l) { if (l == null || !isFinite(l)) return; o.limit = l; top = Math.min(o.max, l); for (const x of [num, range]) x.max = String(top); kn.setMax(top); show(); },
      disable(d, reason) { disabled = !!d; why = reason || ""; show(); },
      get value() { return applied; },
    };
  }

  // Big measured value.
  // onOff: a 1/0 channel (telemetry/1: <output>.on) shown as ON or OFF
  const isOnOff = (name) => /(^|\.)on$/.test(name || "");
  function readout(label, unit, dec, onOff) {
    const b = el("b", {}, "–", unit && !onOff ? el("small", {}, unit) : null);
    const node = el("div", { class: "ro" }, b, el("span", {}, label));
    return { node, set(v) { b.firstChild.textContent = onOff ? (v == null ? "–" : v ? "ON" : "OFF") : fmt(v, dec); }, hot(h) { node.classList.toggle("hot", !!h); } };
  }

  // -- previews: small drawings for the bench's panel picker ------------------------------------------
  const svgPv = (w, h, inner) => { const d = document.createElement("div"); d.className = "pv"; d.innerHTML = '<svg viewBox="0 0 ' + w + " " + h + '" aria-hidden="true">' + inner + "</svg>"; return d; };
  const pv = {
    screen: () => svgPv(120, 72, '<rect x="2" y="2" width="116" height="68" rx="5" class="pv-dark"/><polyline points="8,48 22,48 26,20 34,56 42,30 50,44 62,44 66,24 74,52 84,36 96,40 112,40" class="pv-trace"/>'),
    camera: () => svgPv(120, 72, '<rect x="2" y="2" width="116" height="68" rx="5" class="pv-dark"/><rect x="38" y="24" width="40" height="28" rx="4" class="pv-line"/><circle cx="58" cy="38" r="9" class="pv-line"/><rect x="46" y="19" width="12" height="6" rx="2" class="pv-line"/>'),
    toggle: () => svgPv(120, 72, '<rect x="26" y="22" width="68" height="30" rx="15" class="pv-on"/><circle cx="78" cy="37" r="11" class="pv-knob"/><text x="44" y="42" class="pv-ontext">ON</text>'),
    slider: () => svgPv(120, 72, '<text x="12" y="26" class="pv-num">12.00</text><rect x="12" y="44" width="96" height="5" rx="2.5" class="pv-track"/><rect x="12" y="44" width="56" height="5" rx="2.5" class="pv-fill"/><circle cx="68" cy="46.5" r="7" class="pv-fill"/>'),
    knob: () => svgPv(120, 72, '<path d="M 38 56 A 26 26 0 1 1 82 56" class="pv-arc"/><path d="M 38 56 A 26 26 0 0 1 64 13" class="pv-arcfill"/><circle cx="60" cy="38" r="17" class="pv-body"/><line x1="60" y1="38" x2="66" y2="24" class="pv-ptr"/>'),
    value: (unit) => svgPv(120, 72, '<text x="60" y="44" text-anchor="middle" class="pv-big">12.34' + (unit ? '<tspan class="pv-unit"> ' + unit.replace(/[<&]/g, "") + "</tspan>" : "") + "</text>"),
    values: () => svgPv(120, 72, '<text x="10" y="30" class="pv-mid">12.0</text><text x="66" y="30" class="pv-mid">0.50</text><text x="10" y="58" class="pv-mid">6.02</text><text x="66" y="58" class="pv-mid">1</text>'),
    chart: () => svgPv(120, 72, '<polyline points="10,8 10,62 112,62" class="pv-axis"/><polyline points="14,50 26,46 38,48 50,30 62,34 74,18 86,24 98,16 110,20" class="pv-curve"/>'),
    psu: () => svgPv(120, 72, '<rect x="8" y="10" width="30" height="16" rx="8" class="pv-on"/><circle cx="30" cy="18" r="6" class="pv-knob"/><text x="46" y="24" class="pv-mid">12.00 V</text><rect x="8" y="40" width="104" height="4" rx="2" class="pv-track"/><rect x="8" y="40" width="58" height="4" rx="2" class="pv-fill"/><rect x="8" y="56" width="104" height="4" rx="2" class="pv-track"/><rect x="8" y="56" width="30" height="4" rx="2" class="pv-fill"/>'),
    level: () => svgPv(120, 72, '<circle cx="36" cy="36" r="28" class="pv-line"/><circle cx="36" cy="36" r="6" class="pv-line"/><circle cx="44" cy="30" r="6" class="pv-fill"/><text x="74" y="30" class="pv-mid">0.4°</text><text x="74" y="54" class="pv-mid">1.2°</text>'),
    microphone: () => svgPv(120, 72, '<rect x="50" y="10" width="20" height="34" rx="10" class="pv-line"/><path d="M 40 36 A 20 20 0 0 0 80 36" class="pv-line"/><line x1="60" y1="56" x2="60" y2="64" class="pv-line"/><polyline points="88,36 94,24 100,46 106,30 112,36" class="pv-trace"/>'),
    button: (label) => { const d = svgPv(120, 72, '<rect x="20" y="22" width="80" height="28" rx="6" class="pv-btn"/>'); const t = document.createElement("span"); t.className = "pv-btnlabel"; t.textContent = label; d.append(t); return d; },
  };
  function preview(p, dev) {
    const t = types.find((x) => x.type === p.type);
    try { return t && t.preview ? t.preview(dev, p) : pv.button(p.title); } catch { return pv.button(p.title); }
  }

  // -- panel registry -----------------------------------------------------------------------------
  const types = [];
  function register(t) { types.push(t); }
  // where: "device" (the device page, which has its own screen, live values and action forms) or
  // "bench" (every panel). A type lists where it is offered in "where"; default: both.
  function panelsFor(dev, where = "device") {
    return types
      .filter((t) => !t.where || t.where.includes(where))
      .flatMap((t) => (t.match(dev) || []).map((p) => ({ type: t.type, title: t.title, ...p })));
  }
  function covers(p) { const t = types.find((x) => x.type === p.type); return (t && t.covers) || []; }
  function render(p, dev, ctx = {}) {
    if (dev.csrf) pageCsrf = dev.csrf;
    const t = types.find((x) => x.type === p.type);
    return t ? t.render(dev, p, ctx) : el("div", { class: "panel" }, "unknown panel " + p.type);
  }

  // -- power_output/1 ---------------------------------------------------------------------------------
  // One shared model per power supply on the page: every panel and element of that supply shows the
  // same state, and the page asks the device once (get_status, get_limits) instead of once per element.
  const keyOf = (a) => (a ? a.ts + " " + a.name : "");
  const powerModels = new Map();
  // what the model is built from: the device's actions as declared (access, confirm, arguments, hints)
  const actionsSig = (dev) => JSON.stringify(dev.actions || []);
  function powerModel(devIn) {
    const cached = powerModels.get(devIn.id);
    if (cached && cached.sig === actionsSig(devIn)) return cached;
    if (cached) cached.dispose(); // the device's actions changed (e.g. another access level): a fresh model
    const dev = { ...devIn }; // the model's own copy of the device state
    const A = byName(dev);
    const props = (A.set_output && A.set_output.input_schema && A.set_output.input_schema.properties) || {};
    const m = { dev, A, props, sig: actionsSig(dev), multi: !!props.id, outputs: new Map(), limits: {}, protection: null, lastSample: 0, error: "" };
    const subs = new Set();
    // holdUntil: right after the device answered, the hub's newest telemetry may still be from before
    // the change (devices send samples every few seconds); it is not applied for a moment.
    let lockStale = false;
    let holdUntil = 0, lastTele = "", alertKey = "last_alert" in dev ? keyOf(dev.last_alert) : undefined, wasOnline = dev.online;
    // A supply without an "id" argument has one output: every id (status, telemetry, element key) is
    // that output. With several outputs each id is its own record.
    const out = (id) => {
      if (!m.multi) { if (!m.outputs.size) m.outputs.set(id, { id }); return m.outputs.values().next().value; }
      if (!m.outputs.has(id)) m.outputs.set(id, { id }); return m.outputs.get(id);
    };
    m.get = (id) => (m.multi ? m.outputs.get(id) : m.outputs.values().next().value) || {};
    // a subscription tied to an element ends once that element was on the page and has left it, or
    // when the element never made it onto the page (e.g. a widget built but not shown)
    function prune() {
      for (const s of [...subs]) if (s.owner) { if (s.owner.isConnected) s.seen = true; else if (s.seen || Date.now() - s.at > 10000) subs.delete(s); }
    }
    // No control of this supply is on the page any more (e.g. the app moved to another page): the
    // model stops polling and is forgotten; the next control builds a fresh one.
    const born = Date.now();
    let everOwned = false, stopLive = null;
    function idle() {
      return ![...subs].some((s) => s.owner) && (everOwned || Date.now() - born > 10000);
    }
    function dispose() {
      if (stopLive) stopLive();
      stopLive = null;
      subs.clear();
      if (powerModels.get(dev.id) === m) powerModels.delete(dev.id);
    }
    m.dispose = dispose;
    function emit() {
      prune();
      for (const s of [...subs]) { try { s.fn(m); } catch (err) { console.error(err); } }
    }
    // A control that appears (rendered, or added to a bench again later) reads the supply's state
    // afresh; controls appearing together share one request.
    let lastRefresh = 0, refreshTimer = null;
    m.subscribe = (fn, owner) => {
      subs.add({ fn, owner, at: Date.now() }); fn(m);
      if (owner) everOwned = true;
      if (owner) { clearTimeout(refreshTimer); refreshTimer = setTimeout(() => { if (Date.now() - lastRefresh > 1000) m.refresh(); }, 50); }
    };
    // the ids changed (e.g. the first status of a supply with several outputs and no telemetry)
    m.onIds = (fn) => { let last = m.ids().join(","); subs.add({ fn: () => { const now = m.ids().join(","); if (now !== last) { last = now; fn(); } } }); };
    m.lock = () => {
      const s = (A.set_output && A.set_output.access) || "normal";
      return !dev.online ? "the device is offline" : dev.read_only ? "the device is read-only" : s === "none" ? "only on the device itself" : "";
    };
    m.ids = () => [...m.outputs.keys()];
    function applyStatus(s) {
      if (!s || !Array.isArray(s.outputs)) return;
      for (const o of s.outputs) {
        const x = out(String(o.id ?? "out1"));
        Object.assign(x, { enabled: o.enabled, v_set: o.v_set, i_set: o.i_set, v: o.v_meas, i: o.i_meas,
          p: o.p_meas ?? (o.v_meas != null && o.i_meas != null ? o.v_meas * o.i_meas : null), mode: o.enabled == null ? null : o.mode || (o.enabled ? "" : "OFF") });
      }
      if (s.limits) m.limits = s.limits;
      m.protection = s.protection && s.protection !== "unknown" ? s.protection : null;
      // optional: why the output cannot simply be changed now, whether a STOP is latched, the protection's thresholds
      m.locked = typeof s.locked === "string" && s.locked ? s.locked : null;
      m.stopActive = typeof s.stop_active === "boolean" ? s.stop_active : null;
      m.watchesLock = "locked" in s;
      for (const o of s.outputs) Object.assign(out(String(o.id ?? "out1")), { ovp: o.ovp_v ?? s.ovp_v ?? null, ocp: o.ocp_a ?? s.ocp_a ?? null });
      m.lastSample = Date.now();
      seeUnknown();
    }
    // The device answers but does not know its supply's values (null): said so, not "measured just now".
    function seeUnknown() {
      const all = [...m.outputs.values()];
      m.unknown = all.length > 0 && all.every((x) => x.enabled === null && x.v == null && x.i == null);
    }
    // telemetry/1 channels <output>.v/.i/.p/.on and, when the device sends them, .v_set/.i_set
    function applyTelemetry(latest) {
      if (!latest || !latest.values || latest.t === lastTele) return false;
      const vals = latest.values;
      // "not known" is never from before a change: it is shown at once, and so is what follows it
      if (Object.keys(vals).some((k) => /\.on$/.test(k) && vals[k] === null)) holdUntil = 0;
      if (Date.now() < holdUntil) return false;
      lastTele = latest.t;
      const ids = new Set(Object.keys(vals).map((k) => k.replace(/\.[^.]+$/, "")).filter((id) => vals[id + ".v"] !== undefined || vals[id + ".on"] !== undefined));
      for (const id of ids) {
        const x = out(id), g = (k) => vals[id + "." + k];
        if (g("v") !== undefined) x.v = g("v");
        if (g("i") !== undefined) x.i = g("i");
        if (g("p") !== undefined) x.p = g("p"); else if (g("v") != null && g("i") != null) x.p = g("v") * g("i");
        // null: the device does not know it (any more); a channel it does not send changes nothing
        if (g("on") !== undefined) x.enabled = g("on") === null ? null : !!g("on");
        if (g("v_set") !== undefined) x.v_set = g("v_set");
        if (g("i_set") !== undefined) x.i_set = g("i_set");
        // CV or CC from the measured values when the setpoints are known
        const was = x.mode;
        if (g("on") === null) x.mode = null;
        else if (g("on") === 0 || g("on") === false) x.mode = "OFF";
        // a device that says it (<output>.cc) knows it better than a guess from the numbers
        else if (g("on") && g("cc") !== undefined) x.mode = g("cc") === null ? "" : g("cc") ? "CC" : "CV";
        else if (g("on") && x.v != null && x.i != null && x.v_set != null && x.i_set != null) x.mode = x.i >= x.i_set * 0.98 && x.v < x.v_set * 0.98 ? "CC" : "CV";
        else if (g("on") && (x.mode === "OFF" || x.mode === null || x.v === null || x.i === null || x.v_set === null || x.i_set === null)) x.mode = "";
        // switched on or off by something else: why it is locked may have changed with it
        if (m.watchesLock && (was === "OFF") !== (x.mode === "OFF")) lockStale = true;
      }
      m.lastSample = Math.min(Date.now(), Date.parse(latest.t) || Date.now());
      seeUnknown();
      return true;
    }
    m.refresh = async () => {
      if (!dev.online || powerModels.get(dev.id) !== m) return;
      lastRefresh = Date.now();
      const res = await call(dev, "get_status", {}, { history: false });
      // a successful read keeps the error of a refused change visible; the next successful change clears it
      if (res.ok) { applyStatus(jsonOf(res)); holdUntil = Date.now() + 7000; } else m.error = res.error;
      if (m.limits.v_max == null && A.get_limits && (A.get_limits.access || "normal") !== "none") {
        const r = await call(dev, "get_limits", {}, { history: false });
        if (r.ok) { const l = jsonOf(r); if (l) m.limits = l; }
      }
      emit();
    };
    // Throws on failure (the setpoint shows the device's value again); the error is in m.error.
    m.setOutput = async (id, args, log) => {
      const full = m.multi ? { id, ...args } : args;
      const res = await run(dev, "set_output", full, { what: "set_output" });
      if (res.cancelled) throw new Error("cancelled");
      if (!res.ok) { m.error = res.error; if (log) log("set_output", full, res); emit(); m.refresh(); throw new Error(res.error); }
      m.error = "";
      applyStatus(jsonOf(res));
      holdUntil = Date.now() + 7000;
      emit();
    };
    m.resetProtection = async (log) => {
      const res = await run(dev, "reset_protection", {}, { what: "reset_protection" });
      if (res.cancelled) return;
      if (!res.ok) { m.error = res.error; if (log) log("reset_protection", {}, res); }
      else {
        // what the device says, next to the panel for a while: reset, nothing to reset, still a short, ...
        const d = jsonOf(res);
        m.note = (d && typeof d.message === "string" && d.message) || "protection reset";
        m.noteUntil = Date.now() + 20000;
      }
      await m.refresh();
    };
    m.releaseStop = async (log) => {
      const res = await run(dev, "release_stop", {}, { what: "release_stop" });
      if (res.cancelled) return;
      if (!res.ok) { m.error = res.error; if (log) log("release_stop", {}, res); }
      else {
        const d = jsonOf(res);
        m.error = "";
        m.note = (d && typeof d.message === "string" && d.message) || "STOP released; the output is still off";
        m.noteUntil = Date.now() + 20000;
      }
      await m.refresh();
    };
    // without stop_active in the status it is not known what the lock is: then the button is offered with any
    m.canRelease = () => !!(m.locked || m.stopActive) && m.stopActive !== false && !!A.release_stop && (A.release_stop.access || "normal") !== "none";
    m.canReset = () => !!(A.reset_protection && (A.reset_protection.access || "normal") !== "none");
    // until the first answer: outputs and last values from the telemetry the page was rendered with
    for (const id of declaredIds(dev)) out(id);
    if (!m.outputs.size && !m.multi) out("out1");
    if (dev.telemetry_latest) applyTelemetry(dev.telemetry_latest);
    stopLive = live(dev.id, (d) => {
      const was = wasOnline;
      wasOnline = dev.online = d.online;
      if (typeof d.read_only === "boolean") dev.read_only = d.read_only; // switched in another tab
      if (d.telemetry_latest) applyTelemetry(d.telemetry_latest);
      // a new warning or alarm (e.g. a tripped protection, which telemetry does not carry): read the status again
      const k = keyOf(d.last_alert);
      if ((d.online && !was) || (alertKey !== undefined && k !== alertKey) || lockStale) { lockStale = false; m.refresh(); }
      alertKey = k;
      emit();
    }, null, dev, () => { // every 2 s: gone from the page? else its age ("measured 5 s ago") moves on
      prune();
      // a lock can end without an event (a charge that ends): asked again now and then while it is shown
      if (!idle()) { if (m.locked && dev.online && Date.now() - lastRefresh > 10000) m.refresh(); emit(); return true; }
      dispose();
      return false;
    });
    powerModels.set(dev.id, m);
    m.refresh();
    return m;
  }
  const isPower = (dev) => { const A = byName(dev); return (dev.traits || []).includes("power_output/1") && A.get_status && A.set_output; };
  const ageText = (t) => { if (!t) return ""; const s = Math.round((Date.now() - t) / 1000); return "measured " + (s < 2 ? "just now" : s < 120 ? s + " s ago" : Math.round(s / 60) + " min ago"); };
  // Output ids known before asking the device: the enum of set_output's "id" argument, else the
  // telemetry channels (<id>.v, <id>.on).
  function declaredIds(dev) {
    const A = byName(dev), idSpec = A.set_output && A.set_output.input_schema && A.set_output.input_schema.properties && A.set_output.input_schema.properties.id;
    if (idSpec && Array.isArray(idSpec.enum) && idSpec.enum.length) return idSpec.enum.map(String);
    return [...new Set((dev.telemetry || []).map((c) => /^(.+)\.(v|on)$/.exec(c.name)).filter(Boolean).map((r) => r[1]))];
  }
  // The outputs a supply's elements are offered for: one element set for a single-output supply;
  // with several outputs, the declared ids, else those the page's model has learnt from get_status.
  function powerIds(dev) {
    const A = byName(dev), multi = !!(A.set_output && A.set_output.input_schema && A.set_output.input_schema.properties && A.set_output.input_schema.properties.id);
    const ids = declaredIds(dev);
    if (!multi) return [ids[0] || "out1"];
    if (ids.length) return ids;
    return powerModels.has(dev.id) ? powerModels.get(dev.id).ids() : [];
  }
  const SETPOINTS = [["voltage_v", "Voltage setpoint", "V", "v_set", "v_max", 60], ["current_a", "Current limit", "A", "i_set", "i_max", 10]];
  function setpointFor(m, id, key, extra) {
    const [, label, unit, field, limit, dflt] = SETPOINTS.find((x) => x[0] === key);
    const spec = m.props[key] || {}, ui = spec.ui || {};
    const sp = setpoint({ label: (m.multi ? id + " · " : "") + label, unit: ui.unit || unit, min: spec.minimum ?? 0, max: spec.maximum ?? dflt,
      step: ui.step || (spec.type === "integer" ? 1 : 0.01), onCommit: (v) => m.setOutput(id, { [key]: v }, extra.log), ...extra });
    return { sp, update: () => { const x = m.get(id); sp.set(x[field]); if (m.limits[limit] != null) sp.setLimit(m.limits[limit]); const why = m.lock(); sp.disable(!!why, why); } };
  }
  function switchFor(m, id, log) {
    // the device's answer arrives while the switch is still busy: show it once the click is done
    const sw = onOff({ title: "Switch " + id + " on or off", onChange: (v) => m.setOutput(id, { enabled: v }, log).catch(() => {}).finally(() => setTimeout(update, 0)) });
    const mode = el("span", { class: "mode" }, "–");
    function update() {
      const x = m.get(id), why = m.lock();
      if (!sw.busy) sw.set(x.enabled);
      sw.disable(!!why, why);
      mode.textContent = x.mode || "–"; mode.className = "mode " + (x.mode || "");
    }
    return { sw, mode, update };
  }
  /** The panel's message line: an error, else the device's last answer worth showing (for a while). */
  function panelMsg(m) {
    return m.error || (m.note && Date.now() < (m.noteUntil || 0) ? m.note : "");
  }
  function protectionNode(m, log) {
    const box = el("span", { class: "prot" });
    return { node: box, update: () => {
      const sig = JSON.stringify([m.protection, m.locked, m.canReset(), m.canRelease()]);
      if (sig === box.dataset.sig) return; // unchanged: a button stays the same one under a finger
      box.dataset.sig = sig;
      box.textContent = "";
      if (m.protection) {
        box.append(el("span", { class: "alert alarm" }, "protection tripped: " + m.protection));
        if (m.canReset()) box.append(" ", el("button", { type: "button", onclick: () => m.resetProtection(log) }, "Reset protection"));
      }
      // a trip says itself why it is locked, unless a STOP is active as well
      if ((m.locked && !m.protection) || m.canRelease()) {
        box.append(el("span", { class: "alert warning", "data-locked": "" }, m.locked || "STOP is active"));
        if (m.canRelease()) box.append(" ", el("button", { type: "button", onclick: () => m.releaseStop(log) }, "Release STOP"));
      }
    } };
  }

  // The whole supply in one panel (device page and bench).
  register({
    type: "power_output",
    title: "Power output",
    covers: ["get_status", "set_output"],
    match(dev) { return isPower(dev) ? [{ key: "power_output" }] : []; },
    preview: () => pv.psu(),
    render(dev, p, ctx) {
      const m = powerModel(dev);
      const msg = el("div", { class: "pmsg mut" }), age = el("span", { class: "mut", style: "font-size:12px" });
      const prot = protectionNode(m, ctx.log);
      const outsBox = el("div");
      const box = el("div", { class: "panel pw", "data-panel": "power_output" },
        el("div", { class: "ph" }, el("h3", {}, p.title || "Power output"), prot.node, el("span", { class: "grow" }), age), outsBox, msg);
      const blocks = new Map();
      function block(id) {
        if (blocks.has(id)) return blocks.get(id);
        const s = switchFor(m, id, ctx.log);
        const v = readout("Voltage", "V", 3), i = readout("Current", "A", 3), pw = readout("Power", "W", 2);
        const sps = SETPOINTS.filter(([k]) => m.props[k]).map(([k]) => setpointFor(m, id, k, { styleKey: dev.id + "." + id + "." + k, log: ctx.log }));
        const guard = el("div", { class: "mut small guard", title: "The output switches off above these values" });
        const title = blocks.size || m.multi ? el("div", { style: "font-weight:600;margin-bottom:6px" }, "Output " + id) : null;
        const node = el("div", { class: "pw-out", "data-output": id }, title,
          el("div", { class: "pw-top" }, s.sw.node, s.mode, el("div", { class: "pw-meas" }, v.node, i.node, pw.node)),
          el("div", { class: "sps" }, ...sps.map((x) => x.sp.node)), guard);
        const b = { update: () => { const x = m.get(id);
          guard.textContent = [x.ovp != null && "OVP " + x.ovp.toFixed(2) + " V", x.ocp != null && "OCP " + x.ocp.toFixed(2) + " A"].filter(Boolean).join(" · "); s.update(); v.set(x.v); i.set(x.i); pw.set(x.p); i.hot(x.mode === "CC"); for (const q of sps) q.update(); } };
        outsBox.append(node); blocks.set(id, b);
        return b;
      }
      m.subscribe(() => {
        for (const id of m.ids()) block(id).update();
        prot.update();
        box.classList.toggle("off", !!m.lock());
        msg.textContent = panelMsg(m); msg.className = "pmsg " + (m.error ? "bad" : "mut");
        age.textContent = m.unknown ? "values not known" : ageText(m.lastSample);
        age.title = m.unknown ? "the device is connected, but it does not know its output's state (its supply does not answer)" : "";
      }, box);
      return box;
    },
  });

  // The supply's parts as separate bench elements: switch, each setpoint (slider or knob).
  register({
    type: "power_switch",
    title: "Output switch",
    where: ["bench"],
    match(dev) { return isPower(dev) ? powerIds(dev).map((id) => ({ key: id, title: "Output switch" + (powerIds(dev).length > 1 ? " " + id : "") })) : []; },
    preview: () => pv.toggle(),
    render(dev, p, ctx) {
      const m = powerModel(dev), s = switchFor(m, p.key, ctx.log), prot = protectionNode(m, ctx.log);
      const msg = el("div", { class: "pmsg bad" });
      const box = el("div", { class: "panel pwsw", "data-panel": "power_switch" }, el("div", { class: "pw-top" }, s.sw.node, s.mode), prot.node, msg);
      m.subscribe(() => { s.update(); prot.update(); msg.textContent = panelMsg(m); }, box);
      return box;
    },
  });
  register({
    type: "power_setpoint",
    title: "Setpoint",
    where: ["bench"],
    match(dev) {
      if (!isPower(dev)) return [];
      const A = byName(dev), props = (A.set_output.input_schema && A.set_output.input_schema.properties) || {}, ids = powerIds(dev);
      const out = [];
      for (const id of ids) for (const [k, label] of SETPOINTS) if (props[k]) for (const style of ["slider", "knob"])
        out.push({ key: id + ":" + k, title: (ids.length > 1 ? id + " " : "") + label + " (" + style + ")", opts: { style } });
      return out;
    },
    preview: (dev, p) => (p.opts && p.opts.style === "knob" ? pv.knob() : pv.slider()),
    render(dev, p, ctx) {
      // the key is <output id>:<argument>; output ids may contain ":" themselves
      const cut = p.key.lastIndexOf(":"), id = p.key.slice(0, cut), key = p.key.slice(cut + 1);
      const m = powerModel(dev);
      if (!SETPOINTS.some((x) => x[0] === key)) return el("div", { class: "panel" }, "unknown setpoint " + p.key);
      // a bench element is either a slider or a knob (two entries in the library), no switch between them
      const q = setpointFor(m, id, key, { style: (p.opts && p.opts.style) || "slider", fixedStyle: true, log: ctx.log });
      // errors (a refused setpoint, a failed status read) as on the switch and the combined panel
      const msg = el("div", { class: "pmsg bad" });
      const box = el("div", { class: "panel pwsp", "data-panel": "power_setpoint" }, q.sp.node, msg);
      m.subscribe(() => { q.update(); msg.textContent = panelMsg(m); }, box);
      return box;
    },
  });

  // -- picture: a screenshot (instruments) or a camera picture (camera/1), bench only ---------------
  register({
    type: "picture",
    title: "Picture",
    where: ["bench"],
    // the device's last kept screenshot, else a drawing
    preview(dev, p) {
      if (p.key === "screenshot" && dev.last_image_id) {
        const d = document.createElement("div"); d.className = "pv pv-img";
        d.append(el("img", { src: "/dashboard/history/" + encodeURIComponent(dev.id) + "/" + dev.last_image_id + "/image", alt: "", loading: "lazy" }));
        return d;
      }
      return p.key === "screenshot" ? pv.screen() : pv.camera();
    },
    match(dev) {
      const A = byName(dev), out = [];
      if (A.screenshot && (A.screenshot.access || "normal") !== "none") out.push({ key: "screenshot", title: "Screen" });
      if ((dev.traits || []).includes("camera/1") && A.capture) {
        const cams = ((A.capture.input_schema && A.capture.input_schema.properties && A.capture.input_schema.properties.camera) || {}).enum;
        if (Array.isArray(cams) && cams.length > 1) for (const c of cams) out.push({ key: "capture:" + c, title: "Camera " + c, params: { camera: c } });
        else out.push({ key: "capture", title: "Camera" });
      }
      return out;
    },
    render(dev, p) {
      const action = p.key.split(":")[0], args = p.params && p.params.camera ? { camera: p.params.camera } : {};
      const spec = byName(dev)[action] || {};
      const img = el("img", { alt: p.title + " of " + dev.id, hidden: true });
      const empty = el("span", { class: "mut" }, "No picture yet.");
      const view = el("div", { class: "pic" }, img, empty);
      if (dev.last_image_id && action === "screenshot") { img.src = "/dashboard/history/" + encodeURIComponent(dev.id) + "/" + dev.last_image_id + "/image"; img.hidden = false; empty.remove(); }
      const take = el("button", { type: "button", class: "primary" }, action === "capture" ? "Take picture" : "Screenshot");
      const auto = el("select", { title: "Refresh while this tab is visible; refreshed frames are not kept in the history" },
        ...[["0", "auto: off"], ["2", "every 2 s"], ["5", "every 5 s"], ["10", "every 10 s"], ["live", "live"]].map(([v, t]) => el("option", { value: v }, t)));
      const full = el("button", { type: "button", title: "Full screen" }, "⤢");
      const st = el("span", { class: "mut", style: "font-size:12px" });
      const box = el("div", { class: "panel picp", "data-panel": "picture" }, view, el("div", { class: "picbar" }, take, auto, full, st));
      let busy = false, token = 0;
      const locked = () => !dev.online || (spec.access || "normal") === "none";
      async function shoot(keep) {
        if (busy) return null;
        busy = true;
        try {
          const res = await call(dev, action, args, { history: keep });
          const im = (res.content || []).find((c) => c.type === "image");
          if (im) { img.src = "data:" + im.mime_type + ";base64," + im.data; img.hidden = false; empty.remove(); st.textContent = new Date().toLocaleTimeString() + " · " + res.duration_ms + " ms"; st.className = "mut"; }
          else { st.textContent = "Error: " + (res.error || "no image"); st.className = "bad"; }
          return res;
        } finally { busy = false; }
      }
      take.addEventListener("click", () => shoot(true));
      full.addEventListener("click", () => { if (!img.hidden && img.requestFullscreen) img.requestFullscreen(); });
      async function loop(my) {
        while (my === token && box.isConnected) {
          const t0 = Date.now(), mode = auto.value;
          let wait = 1000;
          if (document.visibilityState === "visible" && !locked()) {
            const res = await shoot(false);
            if (my !== token) break;
            if (res && res.auth) { auto.value = "0"; break; }
            const period = mode === "live" ? 0 : Number(mode) * 1000;
            wait = res && !res.ok ? Math.max(period, 3000) : Math.max(150, period - (Date.now() - t0));
          }
          await new Promise((r) => setTimeout(r, wait));
        }
      }
      auto.addEventListener("change", () => { token++; if (auto.value !== "0") loop(token); });
      const lock = () => { take.disabled = locked(); auto.disabled = !dev.online; take.title = !dev.online ? "the device is offline" : (spec.access || "normal") === "none" ? "pictures are switched off for this device" : ""; };
      live(dev.id, (d) => { dev.online = d.online; lock(); }, box);
      lock();
      return box;
    },
  });

  // -- level: a spirit level for devices with tilt channels (the app's sensors driver) ----------------
  register({
    type: "level",
    title: "Level",
    preview: () => pv.level(),
    covers: ["zero", "clear_zero"],
    match(dev) {
      const t = (dev.telemetry || []).map((c) => c.name);
      return t.includes("tilt.pitch") && t.includes("tilt.roll") ? [{ key: "level" }] : [];
    },
    render(dev, p, ctx = {}) {
      const A = byName(dev);
      const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
      svg.setAttribute("viewBox", "-60 -60 120 120");
      svg.setAttribute("class", "lv-svg");
      svg.setAttribute("role", "img");
      svg.innerHTML = '<circle r="56" class="lv-ring"/><circle r="12" class="lv-target"/><line x1="-56" y1="0" x2="56" y2="0" class="lv-cross"/><line x1="0" y1="-56" x2="0" y2="56" class="lv-cross"/><circle r="9" class="lv-bubble"/>';
      const bubble = svg.querySelector(".lv-bubble");
      const ro = { pitch: readout("Pitch", "°", 2), roll: readout("Roll", "°", 2), angle: readout("Tilt", "°", 2) };
      const msg = el("div", { class: "pmsg" });
      const btns = el("div", { class: "lv-btns" });
      const act = async (name, busyText, doneText) => {
        msg.textContent = busyText; msg.classList.remove("bad");
        const r = await run(dev, name, {}, { history: false });
        if (r.ok) msg.textContent = doneText;
        else { msg.textContent = r.error || "error"; msg.classList.add("bad"); if (ctx.log) ctx.log(name, {}, r); }
      };
      if (A.zero) btns.append(el("button", { type: "button", class: "primary", title: "Take the current position as level (0°)", onclick: () => act("zero", "Setting the zero…", "This position is now 0°.") }, "Zero here"));
      if (A.clear_zero) btns.append(el("button", { type: "button", title: "Show the angles relative to true level again", onclick: () => act("clear_zero", "…", "Relative to true level again.") }, "True level"));
      const box = el("div", { class: "panel lv", "data-panel": "level" },
        el("div", { class: "lv-body" }, svg, el("div", { class: "lv-ros" }, ro.pitch.node, ro.roll.node, ro.angle.node)), btns, msg);
      const show = (latest) => {
        if (!latest || !latest.values) return;
        const v = latest.values, pitch = v["tilt.pitch"], roll = v["tilt.roll"], angle = v["tilt.angle"];
        ro.pitch.set(pitch); ro.roll.set(roll); ro.angle.set(angle);
        if (typeof pitch !== "number" || typeof roll !== "number") return;
        // the bubble goes to the high side, as in a spirit level; the ring is ±10°
        const clamp = (x) => Math.max(-46, Math.min(46, x));
        bubble.setAttribute("cx", String(clamp(-roll * 4.6)));
        bubble.setAttribute("cy", String(clamp(-pitch * 4.6)));
        bubble.classList.toggle("ok", typeof angle === "number" && angle < 0.5);
        svg.setAttribute("aria-label", "pitch " + pitch + "°, roll " + roll + "°");
      };
      show(dev.telemetry_latest);
      live(dev.id, (d) => show(d.telemetry_latest), box, dev);
      return box;
    },
  });

  // -- microphone: record a few seconds, then a player, the spectrogram and what was heard (audio/1) ---------
  register({
    type: "microphone",
    title: "Microphone",
    preview: () => pv.microphone(),
    covers: ["record_audio"],
    match(dev) {
      return (dev.traits || []).includes("audio/1") && byName(dev).record_audio ? [{ key: "microphone" }] : [];
    },
    render(dev, p, ctx = {}) {
      const secs = el("select", { "aria-label": "length" }, ...[2, 5, 10, 30].map((n) => el("option", { value: String(n), ...(n === 5 ? { selected: "" } : {}) }, n + " s")));
      // two microphones as left and right, on phones that offer it
      const spec = byName(dev).record_audio;
      const canStereo = !!(spec.input_schema && spec.input_schema.properties && spec.input_schema.properties.channels);
      const two = el("input", { type: "checkbox", "data-stereo": "" });
      const msg = el("div", { class: "pmsg" });
      const out = el("div", { class: "mic-out" });
      const btn = el("button", { type: "button", class: "primary" }, "Record");
      btn.addEventListener("click", async () => {
        const n = Number(secs.value);
        btn.disabled = true; msg.classList.remove("bad"); msg.textContent = "Recording " + n + " s…";
        // the recording itself takes n seconds: the request waits that long plus time for the upload
        const args = { seconds: n, ...(canStereo && two.checked ? { channels: 2 } : {}) };
        const r = await run(dev, "record_audio", args, { what: "a " + n + " s recording", timeout_ms: n * 1000 + 30000 });
        btn.disabled = false;
        if (r.cancelled) { msg.textContent = ""; return; }
        if (ctx.log) ctx.log("record_audio", args, r);
        if (!r.ok) { msg.textContent = r.error || "error"; msg.classList.add("bad"); return; }
        out.textContent = "";
        const a = (r.content || []).find((c) => c.type === "audio");
        const img = (r.content || []).find((c) => c.type === "image");
        const s = jsonOf(r) || {};
        if (a) out.append(el("audio", { class: "rec", controls: "", src: "data:" + a.mime_type + ";base64," + a.data, "data-audio": "" }));
        if (img) out.append(el("img", { class: "mic-spec", alt: "spectrogram: time left to right, frequency bottom to top", src: "data:" + img.mime_type + ";base64," + img.data }));
        const loud = (s.loudest || [])[0];
        const tones = s.tones || [];
        msg.textContent = [
          typeof s.rms_dbfs === "number" ? "level " + s.rms_dbfs + " dBFS (peak " + s.peak_dbfs + ")" : "",
          loud ? "loudest " + loud.hz + " Hz" : "",
          tones.length ? tones.length + " tone" + (tones.length === 1 ? "" : "s") + " (" + [...new Set(tones.map((t) => t.hz + " Hz"))].slice(0, 3).join(", ") + ")" : "",
          s.stereo ? s.stereo.verdict : "",
          s.warning || "",
        ].filter(Boolean).join(" · ");
      });
      return el("div", { class: "panel mic", "data-panel": "microphone" }, el("div", { class: "mic-row" }, btn, secs, canStereo ? el("label", { class: "chk" }, two, " stereo") : ""), msg, out);
    },
  });

  // -- readouts: the device's telemetry channels as big live values, bench only -----------------------
  register({
    type: "readouts",
    title: "Live values",
    where: ["bench"],
    preview: () => pv.values(),
    match(dev) { return (dev.telemetry || []).length ? [{ key: "readouts" }] : []; },
    render(dev) {
      const box = el("div", { class: "panel ros", "data-panel": "readouts" });
      const ro = new Map();
      for (const c of dev.telemetry.slice(0, 24)) { const r = readout(c.label || c.name, c.unit || "", "auto", isOnOff(c.name)); ro.set(c.name, r); box.append(r.node); }
      const age = el("div", { class: "mut", style: "font-size:12px;flex-basis:100%" });
      box.append(age);
      const show = (latest) => {
        if (!latest || !latest.values) return;
        for (const [k, v] of Object.entries(latest.values)) { const r = ro.get(k); if (r) r.set(v); }
        age.textContent = "newest sample " + new Date(latest.t).toLocaleTimeString();
      };
      show(dev.telemetry_latest);
      live(dev.id, (d) => show(d.telemetry_latest), box, dev);
      return box;
    },
  });

  // -- value: one telemetry channel of any device as a big number, bench only ---------------------------
  register({
    type: "value",
    title: "Value",
    where: ["bench"],
    match(dev) { return (dev.telemetry || []).map((c) => ({ key: c.name, title: (c.label || c.name) + (c.unit ? " (" + c.unit + ")" : "") })); },
    preview: (dev, p) => pv.value(((dev.telemetry || []).find((c) => c.name === p.key) || {}).unit || ""),
    render(dev, p) {
      const c = (dev.telemetry || []).find((x) => x.name === p.key) || { name: p.key };
      const r = readout(c.label || c.name, c.unit || "", "auto", isOnOff(c.name));
      const age = el("div", { class: "mut", style: "font-size:11px" });
      const box = el("div", { class: "panel valp", "data-panel": "value" }, r.node, age);
      let last = "";
      const show = (latest) => {
        if (!latest || !latest.values || !(p.key in latest.values) || latest.t === last) return;
        last = latest.t; r.set(latest.values[p.key]); age.textContent = new Date(latest.t).toLocaleTimeString();
      };
      show(dev.telemetry_latest);
      live(dev.id, (d) => show(d.telemetry_latest), box, dev);
      return box;
    },
  });

  const human = (name) => name.replace(/_/g, " ").replace(/^./, (c) => c.toUpperCase());

  // -- chart: one telemetry channel over time, bench only. Drawn by the app (components/BenchChart.tsx,
  // through PanelMount); here it only says what there is to add.
  register({
    type: "chart",
    title: "Chart",
    where: ["bench"],
    preview: () => pv.chart(),
    match(dev) { return (dev.telemetry || []).map((c) => ({ key: c.name, title: (c.label || c.name) + " over time" })); },
    render: () => el("div", { class: "panel" }),
  });

  // -- control: one argument of one action as a switch, slider or knob, for any device, bench only ------
  // Built from what the device declares: a boolean is a switch; a number with minimum and maximum a
  // slider or a knob. A second, required argument with a few choices (which relay?) gives one control
  // per choice. The hint "channel" on the argument names the telemetry channel with its current value.
  const MAX_CHOICES = 16;
  function controlsOf(dev) {
    const out = [];
    for (const a of dev.actions || []) {
      // only what sets something: a reading action's arguments (a picture's width) are no control. An
      // action that asks first (confirm) is a form with a button, not something to drag; one with "uses"
      // starts a recording: its yes and no say what to record, they switch nothing. Testing and service
      // (advanced) are not for a bench
      if (!a.mutating || a.advanced || a.name === "emergency_stop" || (a.access || "normal") === "none" || a.confirm || a.uses || (a.name === "set_output" && isPower(dev))) continue;
      const props = (a.input_schema && a.input_schema.properties) || {}, req = (a.input_schema && a.input_schema.required) || [];
      const fits = Object.entries(props).filter(([, s]) => s && (s.type === "boolean" || rangeOf(s)));
      for (const [arg, s] of fits) {
        const others = req.filter((n) => n !== arg);
        const sel = others.length === 1 ? props[others[0]] : null;
        if (others.length > 1 || (sel && !(Array.isArray(sel.enum) && sel.enum.length && sel.enum.length <= MAX_CHOICES))) continue;
        const name = ((a.ui && a.ui.label) || human(a.name)) + (fits.length > 1 ? " · " + human(arg) : "");
        for (const v of sel ? sel.enum : [undefined]) {
          const key = a.name + "|" + arg + (sel ? "|" + JSON.stringify(v) : "");
          if (key.length > 100) continue;
          const base = { key, title: name + (sel ? " " + v : ""), params: { action: a.name, arg, fixed: sel ? { [others[0]]: v } : {} } };
          if (s.type === "boolean") out.push(base);
          // a knob turns from where it is: only where the current value is known
          else for (const style of channelOf(dev, s, base.params.fixed) ? ["slider", "knob"] : ["slider"]) out.push({ ...base, title: base.title + " (" + style + ")", opts: { style } });
        }
      }
    }
    return out;
  }
  // the declared telemetry channel an argument's hint names, "relay{relay}.on" with the chosen relay; "" without one
  function channelOf(dev, s, fixed) {
    const c = s.ui && s.ui.channel;
    if (typeof c !== "string") return "";
    const name = c.replace(/\{([^{}]+)\}/g, (m, n) => (fixed && n in fixed ? String(fixed[n]) : m));
    return (dev.telemetry || []).some((x) => x.name === name) ? name : "";
  }
  // { min, max, step } of a number that makes sense to drag, else null: the device marks it as a slider
  // or gives whole numbers or a step, in at most 10000 steps
  function rangeOf(s) {
    if ((s.type !== "number" && s.type !== "integer") || Array.isArray(s.enum)) return null;
    const min = s.minimum, max = s.maximum, ui = s.ui || {};
    if (typeof min !== "number" || typeof max !== "number" || !(max > min) || ui.widget === "number") return null;
    const given = typeof ui.step === "number" && ui.step > 0 ? ui.step : s.type === "integer" ? 1 : 0;
    if (!given && ui.widget !== "slider") return null;
    // without a step: about 200 steps, rounded to 1, 2 or 5 of a decade
    const raw = (max - min) / 200, dec = 10 ** Math.floor(Math.log10(raw)), f = raw / dec;
    const step = given || Number(((f <= 1 ? 1 : f <= 2 ? 2 : f <= 5 ? 5 : 10) * dec).toPrecision(1));
    return (max - min) / step > 10000 ? null : { min, max, step };
  }
  register({
    type: "control",
    title: "Control",
    where: ["bench"],
    match: controlsOf,
    preview: (dev, p) => (!p.opts || !p.opts.style ? pv.toggle() : p.opts.style === "knob" ? pv.knob() : pv.slider()),
    render(dev, p, ctx = {}) {
      const { action, arg, fixed } = p.params || {};
      const a = byName(dev)[action], s = a && a.input_schema && a.input_schema.properties && a.input_schema.properties[arg];
      if (!s) return el("div", { class: "panel" }, "the device no longer has this control");
      const ui = s.ui || {}, isSwitch = s.type === "boolean", r = isSwitch ? null : rangeOf(s);
      const channel = channelOf(dev, s, fixed), known = !!channel;
      const msg = el("div", { class: "pmsg bad" });
      let value = null; // what the device has, as far as it is known, else what was sent last
      let lost = false; // the channel says that the device does not know it (null)
      let sent = null, sentUntil = 0; // just applied: samples from before it are not shown
      const same = (x, y) => (isSwitch ? !!x === !!y : Math.abs(x - y) < r.step / 2);
      async function apply(v) {
        const args = { ...fixed, [arg]: v };
        const res = await run(dev, action, args, { what: p.title });
        if (res.cancelled) throw new Error("cancelled");
        if (!res.ok) { msg.textContent = res.error || "error"; if (ctx.log) ctx.log(action, args, res); throw new Error(res.error); }
        msg.textContent = "";
        // the device may answer with what it made of the value (a limit, a rounding)
        const j = jsonOf(res), back = j && typeof j === "object" ? j[arg] : undefined;
        value = typeof back === typeof v ? back : v;
        sent = value; sentUntil = Date.now() + 5000;
      }
      let w;
      if (isSwitch) {
        const sw = onOff({ title: p.title, onChange: (v) => apply(v).catch(() => {}).finally(() => setTimeout(() => w.show(), 0)) });
        const swBox = el("div", { class: "pw-top" }, sw.node);
        // its state is not reported, or the device does not know it: two buttons, the last one that worked marked
        let busy = false, off = "";
        const btns = [["On", true], ["Off", false]].map(([t, v]) => el("button", { type: "button", "aria-pressed": "false", onclick: async () => {
          if (busy) return;
          busy = true; show();
          try { await apply(v); } catch {} finally { busy = false; show(); }
        } }, t));
        const btnBox = el("div", { class: "row", role: "group", "aria-label": p.title }, ...btns);
        const show = () => { const asSwitch = known && !lost; if (!sw.busy) sw.set(value); swBox.style.display = asSwitch ? "" : "none"; btnBox.style.display = asSwitch ? "none" : ""; marks(); };
        const marks = () => btns.forEach((b, i) => { const on = value === (i === 0); b.classList.toggle("primary", on); b.setAttribute("aria-pressed", String(on)); b.disabled = busy || !!off; b.title = off || (value == null ? "the device does not report its state" : ""); });
        w = { node: el("div", {}, swBox, btnBox), show, disable: (d, why) => { sw.disable(d, why); off = d ? why : ""; show(); } };
      } else {
        const sp = setpoint({ label: p.title.replace(/ \((slider|knob)\)$/, ""), unit: ui.unit || (a.ui && a.ui.unit) || "", min: r.min, max: r.max, step: r.step, base: r.min, fixedStyle: true,
          style: (p.opts && p.opts.style) || "slider", onCommit: async (v) => { try { await apply(v); } finally { if (value != null) sp.set(value); } } });
        w = { node: sp.node, show: () => sp.set(value), disable: sp.disable };
      }
      const box = el("div", { class: "panel ctl" + (isSwitch ? " pwsw" : " pwsp"), "data-panel": "control", "data-control": p.key }, w.node, msg);
      const lock = () => { const why = !dev.online ? "the device is offline" : a.mutating && dev.read_only ? "the device is read-only" : ""; w.disable(!!why, why); };
      const sample = (latest) => {
        const raw = known && latest && latest.values ? latest.values[channel] : undefined;
        if (raw === undefined) return;
        const held = sent != null && Date.now() < sentUntil;
        if (raw === null) {
          // the old value is no longer true; one sent from here on is shown as sent
          if (held || lost) return;
          lost = true; sent = null; value = null; w.show();
          return;
        }
        const v = isSwitch ? !!raw : raw;
        if (held && !same(v, sent)) return;
        lost = false; sent = null; value = v; w.show();
      };
      sample(dev.telemetry_latest);
      w.show();
      live(dev.id, (d) => { dev.online = d.online; if (typeof d.read_only === "boolean") dev.read_only = d.read_only; lock(); sample(d.telemetry_latest); }, box, known ? dev : undefined);
      lock();
      return box;
    },
  });

  // -- action: one action of any device as a small form or a single button, bench only ---------------
  function field(name, spec, required, dev) {
    const ui = spec.ui || {}, unit = ui.unit || "";
    const short = unit && name.toLowerCase().endsWith("_" + unit.toLowerCase()) ? name.slice(0, -unit.length - 1) : name;
    const label = el("label", { title: spec.description || "" }, human(ui.options_from ? short.replace(/_id$/, "") : short) + (unit ? " (" + unit + ")" : "") + (required ? " *" : ""));
    let input;
    if (Array.isArray(spec.enum)) {
      input = el("select", {});
      if (!required && spec.default === undefined) input.append(el("option", { value: "" }, "—"));
      for (const v of spec.enum) input.append(el("option", { value: JSON.stringify(v), selected: spec.default === v }, String(v)));
      input.read = () => (input.value === "" ? undefined : JSON.parse(input.value));
    } else if (spec.type === "boolean") {
      input = el("select", {}, el("option", { value: "" }, "—"), el("option", { value: "true", selected: spec.default === true }, "yes"), el("option", { value: "false", selected: spec.default === false }, "no"));
      input.read = () => (input.value === "" ? undefined : input.value === "true");
    } else if (spec.type === "number" || spec.type === "integer") {
      input = el("input", { type: "number", step: ui.step || (spec.type === "integer" ? 1 : "any"), min: spec.minimum, max: spec.maximum, value: spec.default, style: "width:7em" });
      input.read = () => (input.value === "" ? undefined : Number(input.value));
    } else if (spec.type === "object" || spec.type === "array") {
      input = el("textarea", { rows: 2, cols: 18, placeholder: "JSON" });
      input.read = () => (input.value.trim() === "" ? undefined : JSON.parse(input.value));
    } else {
      input = el("input", { type: "text", value: spec.default ?? "", style: "width:10em" });
      input.read = () => (input.value === "" ? undefined : input.value);
    }
    input.dataset.name = name;
    label.append(input);
    const f = { label, input };
    // choices that come from the device: a list in place of the field once they are known
    if (ui.options_from) {
      // read again when the field gets the focus: what was added meanwhile is in the list
      let sig = "";
      const load = () => options(dev, spec).then((list) => {
        const now = JSON.stringify(list);
        if (!list || now === sig || (!list.length && f.input.tagName !== "SELECT")) return;
        sig = now;
        const old = f.input, was = old.value, sel = el("select", {}, el("option", { value: "" }, "—"));
        for (const o of list) sel.append(el("option", { value: o.value, title: o.value, selected: o.value === was }, o.label));
        if (was && !list.some((o) => o.value === was)) sel.append(el("option", { value: was, selected: true }, was));
        if (old.tagName === "SELECT") { old.replaceChildren(...sel.childNodes); old.value = was; return; } // keeps the focus; the browser would choose another entry
        const num = spec.type === "number" || spec.type === "integer";
        sel.read = () => (sel.value === "" ? undefined : num ? Number(sel.value) : sel.value);
        sel.dataset.name = name;
        const focus = document.activeElement === old;
        old.replaceWith(sel);
        f.input = sel;
        if (focus) sel.focus();
      });
      f.label.addEventListener("focusin", load);
      load();
    }
    return f;
  }
  function resultNode(res) {
    const box = el("div", { class: "actres" });
    if (res.ok === false) box.append(el("div", { class: "bad" }, "Error: " + (res.error || "unknown error")));
    for (const c of res.content || []) {
      if (c.type === "text") box.append(el("pre", { class: "mono" }, c.text.slice(0, 2000)));
      else if (c.type === "image") box.append(el("img", { src: "data:" + c.mime_type + ";base64," + c.data, alt: "image from device" }));
      else if (c.type === "file") box.append(el("button", { type: "button", class: "small", onclick: () => saveFile(fileBytes(c), c.name, c.mime_type) }, "Download " + c.name));
      else if (c.type === "json") box.append(el("pre", { class: "mono" }, JSON.stringify(c.data, null, 1).slice(0, 2000)));
    }
    return box;
  }
  // -- jobs: something the device does by itself for a while (docs/traits/README.md): charge a battery,
  // run a program, record. One panel for all three: choose, check, start, follow, stop, results.
  const JOBS = [
    { type: "battery_charger", trait: "battery_charger/1", title: "Battery charger", start: "start_charge", check: "check_charge", stop: "stop_charge", status: "get_charge_status",
      pick: ["battery_id", "battery"], from: { action: "list_batteries", items: "batteries" }, go: "Start charging", halt: "Stop charging", part: "soc",
      history: { action: "get_charge_history", items: "charges", title: "Last charges" } },
    { type: "sequencer", trait: "sequencer/1", title: "Programs", start: "run_sequence", check: "check_sequence", stop: "stop_sequence", status: "get_sequence_status",
      pick: ["sequence_id", "sequence"], from: { action: "list_sequences", items: "sequences" }, go: "Run", halt: "Stop program", part: "progress",
      results: "get_sequence_results" },
    { type: "recorder", trait: "recorder/1", title: "Recordings", start: "start_recording", stop: "stop_recording", list: "list_recordings", items: "recordings",
      go: "Start recording", halt: "Stop recording", file: "get_recording_csv", pick: [] },
  ];
  const usable = (dev, name) => { const a = name && byName(dev)[name]; return a && (a.access || "normal") !== "none" ? a : null; };
  const duration = (x) => { const t = Math.max(0, Math.round(x)), h = Math.floor(t / 3600), p2 = (n) => String(n).padStart(2, "0"); return h ? h + ":" + p2(Math.floor((t % 3600) / 60)) + ":" + p2(t % 60) : Math.floor(t / 60) + ":" + p2(t % 60); };
  const sizeText = (n) => (n < 1000 ? n + " B" : n < 1e6 ? (n / 1000).toFixed(1) + " kB" : (n / 1e6).toFixed(1) + " MB");
  const whenShort = (iso) => { const t = Date.parse(iso || ""); return isNaN(t) ? "" : new Date(t).toLocaleString([], { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" }); };
  function saveFile(data, name, type) {
    const url = URL.createObjectURL(new Blob([data], { type })), a = el("a", { href: url, download: name });
    document.body.append(a); a.click(); a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 10000);
  }
  const fileBytes = (c) => Uint8Array.from(atob(c.data), (x) => x.charCodeAt(0));

  /** Results as columns and rows: a curve of one column over another, the table and a CSV. */
  function resultsNode(d) {
    const cols = (d && Array.isArray(d.columns) ? d.columns : []).map((c) => (c && typeof c === "object" ? { name: String(c.name || ""), unit: c.unit ? String(c.unit) : "" } : { name: String(c), unit: "" }));
    const rows = d && Array.isArray(d.rows) ? d.rows.filter(Array.isArray) : [];
    if (!cols.length || !rows.length) return el("p", { class: "mut small" }, "No readings yet.");
    const head = (c) => c.name + (c.unit ? " (" + c.unit + ")" : ""), box = el("div", { "data-results": "" });
    const numeric = cols.map((_, i) => rows.filter((r) => typeof r[i] === "number").length > 1);
    const able = cols.map((_, i) => i).filter((i) => numeric[i]);
    if (able.length > 1) {
      // over the setpoint rather than over the step number, where there is one
      let x = able.length > 2 && /^(step|row|n|#|index)$/i.test(cols[able[0]].name) ? able[1] : able[0], y = able[able.length - 1];
      const plot = el("div", {});
      const choose = (label, get, set) => el("label", { class: "small mut" }, label + " ", el("select", { onchange: (ev) => { set(Number(ev.target.value)); draw(); } }, ...able.map((i) => el("option", { value: i, selected: i === get() }, head(cols[i])))));
      const draw = () => {
        const pts = rows.filter((r) => typeof r[x] === "number" && typeof r[y] === "number").map((r) => [r[x], r[y]]);
        const xs = pts.map((q) => q[0]), ys = pts.map((q) => q[1]), W = 600, H = 200, P = 40;
        const lim = (v) => { let lo = Infinity, hi = -Infinity; for (const q of v) { if (q < lo) lo = q; if (q > hi) hi = q; } return lo === hi ? [lo - 1, hi + 1] : [lo, hi]; };
        const [x0, x1] = lim(xs), [y0, y1] = lim(ys), f = (n) => String(Number(n.toPrecision(3)));
        const X = (v) => (P + ((v - x0) / (x1 - x0)) * (W - 2 * P)).toFixed(1), Y = (v) => (H - P - ((v - y0) / (y1 - y0)) * (H - 2 * P)).toFixed(1);
        plot.innerHTML = '<svg class="plot" viewBox="0 0 ' + W + " " + H + '" role="img" aria-label="curve"><line x1="' + P + '" y1="' + (H - P) + '" x2="' + (W - P) + '" y2="' + (H - P) + '" stroke="currentColor" stroke-opacity=".3"/><line x1="' + P + '" y1="' + P + '" x2="' + P + '" y2="' + (H - P) + '" stroke="currentColor" stroke-opacity=".3"/><polyline points="' + pts.map((q) => X(q[0]) + "," + Y(q[1])).join(" ") + '" fill="none" stroke="var(--accent)" stroke-width="1.6"/>' +
          (pts.length <= 60 ? pts.map((q) => '<circle cx="' + X(q[0]) + '" cy="' + Y(q[1]) + '" r="2.5" fill="var(--accent)"/>').join("") : "") +
          '<g font-size="12" fill="currentColor"><text x="2" y="' + (P + 4) + '">' + f(y1) + '</text><text x="2" y="' + (H - P) + '">' + f(y0) + '</text><text x="' + P + '" y="' + (H - 14) + '">' + f(x0) + '</text><text x="' + (W - P) + '" y="' + (H - 14) + '" text-anchor="end">' + f(x1) + "</text></g></svg>";
      };
      draw();
      box.append(plot, el("div", { class: "row" }, choose("Curve", () => y, (i) => (y = i)), choose("over", () => x, (i) => (x = i))));
    }
    const cell = (v) => (v == null ? "–" : typeof v === "number" ? String(Number(v.toPrecision(6))) : String(v));
    const SHOW = 100;
    const csvCell = (v) => { const t = v == null ? "" : String(v), q = typeof v === "string" && /^[=+\-@\t]/.test(t) ? "'" + t : t; return /[",\r\n]/.test(q) ? '"' + q.replace(/"/g, '""') + '"' : q; };
    box.append(el("div", { class: "tablebox" }, el("table", { class: "res" }, el("thead", {}, el("tr", {}, ...cols.map((c) => el("th", {}, head(c))))), el("tbody", {}, ...rows.slice(0, SHOW).map((r) => el("tr", {}, ...cols.map((_, i) => el("td", {}, cell(r[i])))))))));
    if (rows.length > SHOW) box.append(el("p", { class: "mut small" }, "The first " + SHOW + " of " + rows.length + " rows; all are in the CSV."));
    box.append(el("button", { type: "button", class: "small", onclick: () => saveFile([cols.map((c) => csvCell(head(c))).join(","), ...rows.map((r) => cols.map((_, i) => csvCell(r[i])).join(","))].join("\r\n") + "\r\n", String(d.name || "results").replace(/[\\/:*?"<>|]/g, "_") + ".csv", "text/csv") }, "Download CSV"));
    return box;
  }

  function jobPanel(J, dev, ctx) {
    const A = byName(dev), start = A[J.start], props = (start.input_schema && start.input_schema.properties) || {};
    const need = new Set((start.input_schema && start.input_schema.required) || []);
    const badge = el("span", { class: "badge" }, "–"), text = el("p", { class: "jobtext", role: "status" }), facts = el("div", { class: "pw-meas jobfacts" });
    const bar = el("div", { class: "jobbar", role: "progressbar", "aria-valuemin": "0", "aria-valuemax": "100", hidden: true }, el("i", {}));
    const msg = el("div", { class: "pmsg" }), more = el("div", {});
    // the form: what is meant (the battery, the program) and what is required; the rest is folded away
    const fields = Object.entries(props).map(([n, spec]) => {
      const list = J.from && J.pick.includes(n) && !(spec.ui && spec.ui.options_from) ? { ...spec, ui: { ...spec.ui, options_from: J.from } } : spec;
      return field(n, list, need.has(n), dev);
    });
    const names = Object.keys(props), first = fields.filter((_, i) => need.has(names[i]) || J.pick.includes(names[i]) || names.length <= 2), rest = fields.filter((f) => !first.includes(f));
    const read = () => { const args = {}; for (const f of fields) { const v = f.input.read(); if (v !== undefined) args[f.input.dataset.name] = v; } return args; };
    const go = el("button", { type: "button", class: "primary" }, J.go), check = J.check && usable(dev, J.check) ? el("button", { type: "button" }, "Check") : null;
    const halt = el("button", { type: "button", class: "jobstop" }, J.halt);
    const form = el("div", { class: "jobform" }, first.length ? el("div", { class: "fields" }, ...first.map((f) => f.label)) : null,
      rest.length ? el("details", { class: "small" }, el("summary", { class: "mut" }, "More options"), el("div", { class: "fields" }, ...rest.map((f) => f.label))) : null,
      el("div", { class: "row" }, check, go));
    const box = el("div", { class: "panel job", "data-panel": J.type },
      el("div", { class: "ph" }, el("h3", {}, J.title), badge, el("span", { class: "grow" })), text, bar, facts, halt, form, msg, more);
    let active = null, busy = false, err = "", lastAsk = 0, asking = false, endedBefore = null;
    const say = (t, bad) => { msg.textContent = t || ""; msg.className = "pmsg " + (bad ? "bad" : "mut"); };
    const lock = () => {
      const why = !dev.online ? "the device is offline" : dev.read_only ? "the device is read-only" : "";
      for (const b of [go, halt]) { b.disabled = busy || !!why; b.title = why; }
      if (check) { check.disabled = busy || !dev.online; check.title = dev.online ? "" : "the device is offline"; }
      box.classList.toggle("off", !dev.online);
    };
    async function act(fn) {
      if (busy) return;
      busy = true; lock();
      try { await fn(); } catch { say("a field does not hold valid JSON", true); } finally { busy = false; lock(); }
    }
    const missing = () => { const i = names.findIndex((n, k) => need.has(n) && fields[k].input.read() === undefined); if (i >= 0) { say("Choose: " + human(names[i].replace(/_id$/, "")), true); fields[i].input.focus(); } return i >= 0; };
    go.addEventListener("click", () => act(async () => {
      if (missing()) return;
      const args = read();
      say("");
      const res = await run(dev, J.start, args, { label: J.go + (J.check ? "" : " on " + dev.id), check: J.check });
      if (res.cancelled) return;
      if (!res.ok) { say(res.error, true); if (ctx.log && !res.refused) ctx.log(J.start, args, res); }
      endedBefore = null;
      await refresh();
    }));
    if (check) check.addEventListener("click", () => act(async () => {
      if (missing()) return;
      const known = (A[J.check].input_schema && A[J.check].input_schema.properties) || {};
      const res = await call(dev, J.check, Object.fromEntries(Object.entries(read()).filter(([k]) => k in known)), { history: false });
      const d = jsonOf(res), no = !res.ok || (d && d.ok === false);
      say(res.ok ? checkText(res) || "OK" : res.error, no);
    }));
    halt.addEventListener("click", () => act(async () => {
      const res = await run(dev, J.stop, {}, { label: J.halt });
      if (res.cancelled) return;
      say(res.ok ? "" : res.error, !res.ok);
      if (!res.ok && ctx.log) ctx.log(J.stop, {}, res);
      await refresh();
    }));

    const num = (v, unit, d) => (typeof v === "number" ? v.toFixed(d) + " " + unit : null);
    function show(st) {
      const was = active;
      active = typeof st.active === "boolean" ? st.active : st.outcome === "running" || st.state === "running";
      box.dataset.active = String(active);
      const ended = st.outcome || st.state;
      badge.textContent = active ? human(String(st.phase_name || st.phase || "running")) : ended === "done" ? "Done" : ended === "aborted" ? "Ended early" : "Ready";
      badge.className = "badge" + (active ? " run" : ended === "aborted" ? " warn" : "");
      text.textContent = st.text || "";
      const part = typeof st[J.part] === "number" ? Math.max(0, Math.min(1, st[J.part])) : null;
      bar.hidden = !(active && part != null);
      if (part != null) { bar.firstChild.style.width = (part * 100).toFixed(1) + "%"; bar.setAttribute("aria-valuenow", String(Math.round(part * 100))); }
      facts.textContent = "";
      const list = [
        ["Battery charge", typeof st.soc === "number" ? Math.round(st.soc * 100) + " %" : null],
        ["Step", active && st.step != null && typeof st.step !== "object" ? st.step + (st.steps ? " of " + st.steps : "") : null],
        ["Voltage", num(st.v, "V", 2)], ["Current", num(st.i, "A", 2)], ["Charged", num(st.ah, "Ah", 2)], ["Energy", num(st.wh, "Wh", 1)],
        ["Running for", active && typeof st.elapsed_s === "number" ? duration(st.elapsed_s) : null], ["Left", active && typeof st.remaining_s === "number" ? "about " + duration(st.remaining_s) : null],
      ];
      for (const [k, v] of list) if (v != null) facts.append(el("div", { class: "ro" }, el("b", {}, v), el("span", { class: "k" }, k)));
      halt.hidden = !active; form.hidden = !!active;
      if (was && !active) later(); // just ended
    }
    // -- what follows: results, the last charges, the recordings
    async function later() {
      if (J.results && usable(dev, J.results)) {
        const res = await call(dev, J.results, {}, { history: false }), d = jsonOf(res);
        more.textContent = "";
        if (res.ok && d && Array.isArray(d.rows) && d.rows.length) more.append(el("h4", {}, "Results" + (d.name ? ": " + d.name : "")), resultsNode(d));
      }
      if (hist && hist.open) loadHistory();
    }
    let hist = null, histList = null, histAsk = 0;
    const picked = J.pick.map((n) => fields[names.indexOf(n)]).find(Boolean);
    async function loadHistory() {
      const arg = picked, v = arg && arg.input.read(), ask = ++histAsk;
      if (v === undefined) { histList.textContent = "Choose a battery first."; return; }
      const res = await call(dev, J.history.action, { [arg.input.dataset.name]: v }, { history: false }), d = jsonOf(res);
      if (ask !== histAsk) return; // another battery was chosen meanwhile
      const items = d && Array.isArray(d[J.history.items]) ? d[J.history.items] : null;
      histList.textContent = "";
      if (!items) { histList.textContent = res.ok ? "" : res.error; return; }
      if (!items.length) histList.textContent = "None yet.";
      for (const it of items.slice(0, 20)) histList.append(el("div", { class: "jobrow" }, el("span", { class: "mut small" }, whenShort(it.started_utc)), el("span", {}, it.text || [it.outcome, num(it.ah, "Ah", 2), num(it.wh, "Wh", 1)].filter(Boolean).join(" · "))));
    }
    if (J.history && usable(dev, J.history.action)) {
      histList = el("div", {});
      hist = el("details", { class: "small", ontoggle: () => { if (hist.open) loadHistory(); } }, el("summary", { class: "mut" }, J.history.title), histList);
      box.append(hist);
      // the list belongs to the chosen battery: never show another one's
      if (picked) picked.label.addEventListener("change", () => { histAsk++; histList.textContent = ""; if (hist.open) loadHistory(); });
    }
    let rowsSig = "";
    function showList(items) {
      const sig = JSON.stringify(items);
      if (sig === rowsSig) return;
      rowsSig = sig;
      more.textContent = "";
      for (const it of items.filter((r) => !r.active).slice(0, 50)) {
        const meta = [whenShort(it.started_utc), typeof it.duration_s === "number" ? duration(it.duration_s) : "", typeof it.bytes === "number" ? sizeText(it.bytes) : ""].filter(Boolean).join(" · ");
        const b = usable(dev, J.file) ? el("button", { type: "button", class: "small", "data-download": it.id, onclick: async () => {
          b.disabled = true; b.textContent = "Loading…";
          const idArg = Object.keys((A[J.file].input_schema && A[J.file].input_schema.properties) || {})[0] || "recording_id";
          const res = await call(dev, J.file, { [idArg]: it.id }, { history: false, timeout_ms: 60000 });
          b.disabled = false; b.textContent = "Download";
          const f = (res.content || []).find((c) => c.type === "file"), t = (res.content || []).find((c) => c.type === "text");
          if (!res.ok || !(f || t)) return say(res.error || "the device sent no file", true);
          say("");
          if (f) saveFile(fileBytes(f), f.name, f.mime_type); else saveFile(t.text, (it.name || it.id) + ".csv", "text/csv");
        } }, "Download") : null;
        more.append(el("div", { class: "jobrow" }, el("span", {}, it.name || it.id), el("span", { class: "mut small" }, meta), b));
      }
    }
    async function refresh() {
      if (asking || !dev.online) return;
      asking = true; lastAsk = Date.now();
      try {
        const res = await call(dev, J.status || J.list, {}, { history: false }), d = jsonOf(res);
        if (!res.ok || !d) { err = res.error || "no status"; say(err, true); return; }
        if (err) { err = ""; say(""); }
        if (J.list) {
          const items = Array.isArray(d[J.items]) ? d[J.items] : [], on = items.find((r) => r.active);
          show(on ? { active: true, text: on.name || on.id, elapsed_s: on.duration_s } : { active: false, text: items.length ? "" : "No recordings yet." });
          showList(items);
        } else {
          show(d);
          if (endedBefore === null) { endedBefore = true; if (!active) later(); }
        }
      } finally { asking = false; lock(); }
    }
    // the status is read again every 4 s while something runs, else every 30 s, and only while the page
    // shows it; a new event (it ended, STOP) asks at once
    let alertKey, wasOn = dev.online, seen = false;
    live(dev.id, (d) => {
      dev.online = d.online; if (typeof d.read_only === "boolean") dev.read_only = d.read_only;
      const k = keyOf(d.last_alert);
      if ((d.online && !wasOn) || (alertKey !== undefined && k !== alertKey)) refresh();
      alertKey = k; wasOn = d.online; lock();
    }, box);
    const born = Date.now(), timer = setInterval(() => {
      if (box.isConnected) seen = true;
      else if (seen || Date.now() - born > 10000) { clearInterval(timer); return; }
      if (!document.hidden && box.isConnected && Date.now() - lastAsk >= (active ? 4000 : 30000)) refresh();
    }, 1000);
    lock(); refresh();
    return box;
  }
  for (const J of JOBS) register({
    type: J.type,
    title: J.title,
    covers: [J.start, J.check, J.stop, J.status, J.list, J.from && J.from.action, J.results, J.history && J.history.action, J.file].filter(Boolean),
    match(dev) { return (dev.traits || []).includes(J.trait) && usable(dev, J.start) && usable(dev, J.stop) && usable(dev, J.status || J.list) ? [{ key: J.type }] : []; },
    preview: () => pv.button(J.go),
    render: (dev, p, ctx = {}) => jobPanel(J, { ...dev }, ctx),
  });

  register({
    type: "action",
    title: "Action",
    where: ["bench"],
    preview: (dev, p) => pv.button(p.title),
    match(dev) {
      return (dev.actions || [])
        // the screenshot and a camera's capture have the picture panel
        .filter((a) => a.name !== "emergency_stop" && !a.advanced && (a.access || "normal") !== "none" && a.name !== "screenshot" && !(a.name === "capture" && (dev.traits || []).includes("camera/1")))
        .map((a) => ({ key: a.name, title: (a.ui && a.ui.label) || human(a.name) }));
    },
    render(dev, p) {
      const a = byName(dev)[p.key];
      const schema = (a && a.input_schema) || {}, req = new Set(schema.required || []);
      const fields = Object.entries(schema.properties || {}).map(([n, s]) => field(n, s, req.has(n), dev));
      // without arguments the button is the action itself ("Stop", "Single"); with them: "Run"
      const label = fields.length ? "Run" : p.title;
      const btn = el("button", { type: "button", class: a && a.mutating ? "" : "primary" }, label);
      const out = el("div");
      const access = (a && a.access) || "normal";
      const box = el("div", { class: "panel actp", "data-panel": "action", "data-action": p.key },
        a && a.description ? el("p", { class: "mut desc", title: a.description }, a.description) : null,
        fields.length ? el("div", { class: "fields" }, ...fields.map((f) => f.label)) : null,
        el("div", { class: "picbar" }, btn, access === "none" ? el("span", { class: "badge" }, "off") : null), out);
      let running = false; // the device poll must not re-enable the button while a request runs
      const lock = () => {
        const why = !a ? "the device no longer has this action" : !dev.online ? "the device is offline" : a.mutating && dev.read_only ? "the device is read-only" : "";
        btn.disabled = running || !!why; btn.title = running ? "running…" : why;
      };
      btn.addEventListener("click", async () => {
        if (running) return;
        let args = {};
        try { for (const f of fields) { const v = f.input.read(); if (v !== undefined) args[f.input.dataset.name] = v; } }
        catch { out.textContent = ""; out.append(el("div", { class: "bad" }, "invalid JSON in a field")); return; }
        running = true; btn.textContent = "Running…"; lock();
        try {
          const res = await run(dev, p.key, args, { what: p.key });
          if (res.cancelled) return;
          out.textContent = ""; out.append(resultNode(res));
        } finally { running = false; btn.textContent = label; lock(); }
      });
      live(dev.id, (d) => { dev.online = d.online; if (typeof d.read_only === "boolean") dev.read_only = d.read_only; lock(); }, box);
      lock();
      return box;
    },
  });

  return { register, panelsFor, render, preview, covers, call, run, ask, options, live, stream, isLive: (id) => !!(streams.get(id) || {}).fresh, setCsrf: (t) => { if (t) pageCsrf = t; }, powerModel, isPower, widgets: { onOff, setpoint, knob, readout }, el, decimals, snap, controlsOf };
})();
`;
