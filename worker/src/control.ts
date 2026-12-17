// Device page: screen (large, full-screen view, fast refresh), actions grouped by effect, SCPI
// console, measurement history and device management (keys, read-only, delete).
// Every request goes through the same path as the MCP tools (queue, read-only rules, audit log).

import { escapeHtml as e } from "./auth";
import { ALERT_JS, ago, alertHtml, flashHtml, layout, readoutsHtml, type Flash } from "./dashboard";
import type { AuditRow, KeyRow } from "./db";
import type { HistoryEntry, StoredEvent } from "./hub";
import { PANELS_CSS, PANELS_JS } from "./panels";
import type { Access, ActionSpec, Manifest } from "./protocol";

export interface DevicePageData {
  login: string;
  csrf: string;
  device: {
    id: string;
    label: string;
    online: boolean;
    last_seen: string | null;
    connected_since: string | null;
    read_only: boolean;
    agent_version: string | null;
  };
  manifest: Manifest | null;
  telemetry_latest: { t: string; values: Record<string, number | null> } | null;
  last_alert: StoredEvent | null;
  keys: KeyRow[]; // this device's keys, newest first
  history: HistoryEntry[];
  audit: AuditRow[];
  events: StoredEvent[];
  flash?: Flash;
}

const PAGE_CSS = `
.devhead{display:flex;gap:16px;align-items:flex-start;flex-wrap:wrap}.devhead .grow{flex:1;min-width:260px}
.devhead h2{font-size:20px;text-transform:none;letter-spacing:0;color:var(--fg);margin:0 0 4px;display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.grid{display:grid;grid-template-columns:minmax(0,1.55fr) minmax(0,1fr);gap:20px;align-items:start}@media (max-width:980px){.grid{grid-template-columns:1fr}}
.screen{position:relative;background:#000;border-radius:8px;border:1px solid var(--line);aspect-ratio:16/10;display:flex;align-items:center;justify-content:center;overflow:hidden}
.screen img{width:100%;height:100%;object-fit:contain;cursor:zoom-in;display:block}
.screen .empty{color:#aaa}
#camMode{margin:0 0 8px}
#camMode button.primary[disabled]{opacity:1;cursor:default}
.shotbar{display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin-top:10px}
.lb{position:fixed;inset:0;background:rgba(0,0,0,.92);display:flex;align-items:center;justify-content:center;z-index:10;cursor:zoom-out}
.lb[hidden]{display:none}.lb img{width:100vw;height:100vh;object-fit:contain}
.lb .cap{position:fixed;left:0;right:0;bottom:0;padding:8px 16px;color:#ddd;font-size:13px;background:rgba(0,0,0,.5)}
.group>summary{font-weight:600;padding:6px 0}.group{border-top:1px solid var(--line);padding:4px 0}.group:first-of-type{border-top:0}
.act{border:1px solid var(--line);border-radius:8px;padding:10px 12px;margin:8px 0}
.act .top{display:flex;gap:8px;align-items:baseline;justify-content:space-between}
.act h3{font-size:14px;margin:0}.act .name{font-size:11px;color:var(--mut)}.act p{margin:2px 0 6px;color:var(--mut);font-size:12px}
.fields{display:flex;flex-wrap:wrap;gap:8px;align-items:end;margin:6px 0}
.fields label{display:flex;flex-direction:column;font-size:12px;color:var(--mut);gap:2px}
#console{height:200px;overflow:auto;background:var(--bg);border:1px solid var(--line);border-radius:6px;padding:8px;margin:8px 0;white-space:pre-wrap}
#log .entry{border-top:1px solid var(--line);padding:8px 0}#log .entry:first-child{border-top:0}
pre{white-space:pre-wrap;overflow-wrap:anywhere;margin:4px 0;max-height:320px;overflow:auto}
.result img,#histView img{max-width:100%;border:1px solid var(--line);border-radius:6px;cursor:zoom-in}
svg.plot{width:100%;height:220px;background:var(--bg);border:1px solid var(--line);border-radius:6px}
.hist td{vertical-align:middle}.hist td.pv{max-width:340px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.hist .args{max-width:260px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
#log .entry .mono{overflow-wrap:anywhere}
.act p.desc{display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden;cursor:pointer}.act p.desc.full{display:block}
details.section{background:var(--card);border:1px solid var(--line);border-radius:10px;padding:12px 16px;margin-bottom:20px}
details.section>summary{font-weight:600}.hist img{width:96px;height:60px;object-fit:contain;background:#000;border-radius:4px;cursor:zoom-in;display:block}
.oldkey code,.oldkey{color:var(--bad)}
#histView:empty{display:none}
.badges .badge{margin-left:2px}.act.off{opacity:.6}.inline-result:empty{display:none}.inline-result{margin-top:6px}
.slider{display:flex;gap:6px;align-items:center}.slider input[type=range]{flex:1;min-width:14em}.fields label:has(.slider){flex:1 1 100%}
.teleCharts{display:grid;grid-template-columns:repeat(auto-fill,minmax(520px,1fr));gap:12px;margin-top:10px}
svg.tplot{height:auto;aspect-ratio:3/1}
.lv-warning{color:var(--warn)}.lv-alarm{color:var(--bad);font-weight:600}#histView{border:1px solid var(--line);border-radius:8px;padding:12px;margin-top:12px}
`;

// The data for the script is embedded as JSON; "<" is escaped so it cannot close the script tag.
function jsonForScript(v: unknown): string {
  return JSON.stringify(v).replace(/</g, "\\u003c");
}

const SCRIPT = String.raw`
const D = JSON.parse(document.getElementById("data").textContent);
const $ = (s) => document.querySelector(s);
const el = (tag, attrs = {}, ...kids) => {
  const n = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k === "class") n.className = v; else if (k.startsWith("on")) n.addEventListener(k.slice(2), v); else if (v !== false && v != null) n.setAttribute(k, v === true ? "" : v);
  }
  for (const k of kids) if (k != null && k !== false) n.append(k instanceof Node ? k : document.createTextNode(String(k)));
  return n;
};
const human = (name) => name.replace(/_/g, " ").replace(/^./, (c) => c.toUpperCase());
const imgUrl = (hid) => "/dashboard/history/" + encodeURIComponent(D.id) + "/" + hid + "/image";

// Never throws: network errors and non-JSON answers (e.g. from a proxy) come back as a failed result,
// so callers such as the screen refresh loop keep running and back off instead of stopping.
async function call(action, args, opts = {}) {
  let resp;
  try {
    resp = await fetch("/dashboard/api/call", {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": D.csrf },
      body: JSON.stringify({ device_id: D.id, action, args, timeout_ms: opts.timeout_ms, history: opts.history !== false, confirmed: opts.confirmed === true }),
    });
  } catch (err) {
    return { ok: false, error: "network error: " + err, content: [], duration_ms: 0 };
  }
  if (resp.status === 401 || resp.status === 403) return { ok: false, auth: true, error: "not logged in or session expired: reload the page", content: [], duration_ms: 0 };
  try {
    return await resp.json();
  } catch {
    return { ok: false, error: "unexpected answer from the server (HTTP " + resp.status + ")", content: [], duration_ms: 0 };
  }
}

// -- full-screen view ----------------------------------------------------------------------
const lb = $("#lightbox"), lbImg = $("#lightbox img"), lbCap = $("#lightbox .cap");
let lbSource = null; // the <img> whose picture is shown (kept in sync while the screen refreshes)
function openLightbox(img, caption) { lbSource = img; lbImg.src = img.src; lbCap.textContent = caption || ""; lb.hidden = false; }
function closeLightbox() { lb.hidden = true; lbSource = null; }
lb.addEventListener("click", closeLightbox);
document.addEventListener("keydown", (ev) => { if (ev.key === "Escape" && !lb.hidden) closeLightbox(); });
document.addEventListener("click", (ev) => {
  const img = ev.target.closest && ev.target.closest("img[data-zoom]");
  if (img) { ev.preventDefault(); openLightbox(img, img.dataset.caption || img.alt); }
});

// -- plots and results ---------------------------------------------------------------------
function asSeries(d) {
  const num = (x) => typeof x === "number";
  if (Array.isArray(d.t_s) && Array.isArray(d.v) && d.t_s.length === d.v.length) return d;
  if (Array.isArray(d.v) && num(d.t0_s) && num(d.dt_s)) return { t_s: d.v.map((_, i) => d.t0_s + i * d.dt_s), v: d.v };
  if (Array.isArray(d.v_min) && Array.isArray(d.v_max) && num(d.t0_s) && num(d.bucket_s)) {
    // Min/max per bucket: the order of min and max inside a bucket is unknown, so it is drawn
    // as an envelope (band between the minima and maxima at the bucket centres), not as samples.
    const t_s = d.v_min.map((_, i) => d.t0_s + (i + 0.5) * d.bucket_s);
    return { t_s, v: d.v_max, v_lo: d.v_min };
  }
  return null;
}
function findSeries(v, depth = 0) {
  if (!v || typeof v !== "object" || depth > 3) return null;
  const s = asSeries(v);
  if (s && s.v.length > 1) return s;
  for (const x of Object.values(v)) { const r = findSeries(x, depth + 1); if (r) return r; }
  return null;
}
function plot(series) {
  const W = 800, H = 220, P = 30;
  const ts = series.t_s, vs = series.v.map((x) => (x == null ? NaN : x));
  const lo = series.v_lo ? series.v_lo.map((x) => (x == null ? NaN : x)) : null;
  const tmin = Math.min(...ts), tmax = Math.max(...ts);
  const all = (lo ? vs.concat(lo) : vs).filter(isFinite);
  let vmin = Math.min(...all), vmax = Math.max(...all);
  if (vmin === vmax) { vmin -= 1; vmax += 1; }
  const x = (t) => P + ((t - tmin) / (tmax - tmin || 1)) * (W - 2 * P);
  const y = (v) => H - P - ((v - vmin) / (vmax - vmin)) * (H - 2 * P);
  const pts = ts.map((t, i) => (isFinite(vs[i]) ? x(t).toFixed(1) + "," + y(vs[i]).toFixed(1) : null)).filter(Boolean).join(" ");
  const ns = "http://www.w3.org/2000/svg";
  const svg = document.createElementNS(ns, "svg");
  svg.setAttribute("viewBox", "0 0 " + W + " " + H); svg.setAttribute("class", "plot");
  const add = (tag, a, text) => { const n = document.createElementNS(ns, tag); for (const k in a) n.setAttribute(k, a[k]); if (text) n.textContent = text; svg.append(n); };
  add("line", { x1: P, y1: H - P, x2: W - P, y2: H - P, stroke: "currentColor", "stroke-opacity": 0.3 });
  add("line", { x1: P, y1: P, x2: P, y2: H - P, stroke: "currentColor", "stroke-opacity": 0.3 });
  if (lo) {
    const loPts = ts.map((t, i) => (isFinite(lo[i]) ? x(t).toFixed(1) + "," + y(lo[i]).toFixed(1) : null)).filter(Boolean);
    add("polygon", { points: pts + " " + loPts.slice().reverse().join(" "), fill: "#2f6fd6", "fill-opacity": 0.25, stroke: "none" });
    add("polyline", { points: loPts.join(" "), fill: "none", stroke: "#2f6fd6", "stroke-width": 1 });
  }
  add("polyline", { points: pts, fill: "none", stroke: "#2f6fd6", "stroke-width": lo ? 1 : 1.2 });
  const fmt = (n) => Number(n.toPrecision(3));
  add("text", { x: 2, y: P + 4, "font-size": 11, fill: "currentColor" }, fmt(vmax) + " V");
  add("text", { x: 2, y: H - P, "font-size": 11, fill: "currentColor" }, fmt(vmin) + " V");
  add("text", { x: P, y: H - 8, "font-size": 11, fill: "currentColor" }, fmt(tmin) + " s");
  add("text", { x: W - P, y: H - 8, "font-size": 11, fill: "currentColor", "text-anchor": "end" }, fmt(tmax) + " s");
  return svg;
}
function renderContent(res, caption) {
  const box = el("div", { class: "result" });
  if (res.ok === false) box.append(el("div", { class: "bad" }, "Error: " + (res.error || "unknown error")));
  for (const item of res.content || []) {
    if (item.type === "text") box.append(el("pre", { class: "mono" }, item.text));
    else if (item.type === "image") box.append(el("img", { src: "data:" + item.mime_type + ";base64," + item.data, alt: "image from device", "data-zoom": true, "data-caption": caption || "" }));
    else if (item.type === "json") {
      const s = findSeries(item.data);
      if (s) box.append(plot(s));
      const txt = JSON.stringify(item.data, null, 2);
      const pre = el("pre", { class: "mono" }, txt);
      box.append(txt.length > 1500 ? el("details", {}, el("summary", { class: "mut" }, "JSON (" + txt.length + " characters)"), pre) : pre);
    }
  }
  return box;
}
function logResult(action, args, res) {
  const head = el("div", {}, el("b", {}, human(action)), " ", el("span", { class: "mono mut" }, JSON.stringify(args || {})), " ",
    el("span", { class: res.ok ? "ok" : "bad" }, res.ok ? "ok" : "error"), el("span", { class: "mut" }, " · " + res.duration_ms + " ms · " + new Date().toLocaleTimeString()));
  const entry = el("div", { class: "entry" }, head, renderContent(res, action + " · " + new Date().toLocaleTimeString()));
  const log = $("#log");
  log.querySelector(".placeholder")?.remove();
  log.prepend(entry);
  while (log.children.length > 15) log.lastChild.remove();
  $("#outputBox").open = true;
  entry.scrollIntoView({ block: "nearest", behavior: "smooth" });
}

// -- emergency stop: stay on the page (the form still works without JavaScript) -------------
$("#estop").addEventListener("submit", async (ev) => {
  ev.preventDefault();
  logResult("emergency_stop", {}, await call("emergency_stop", {}));
});

// -- screen ------------------------------------------------------------------------------------
const shot = $("#shot");
if (shot) {
  const state = $("#shotState"), sel = $("#shotAuto");
  let busy = false;
  // keep: manual screenshots go into the history, auto-refreshed frames do not
  async function refreshShot(keep) {
    if (busy) return null;
    busy = true; if (keep) state.textContent = "loading…";
    try {
      // a person pressed the button or started the refresh: that is the explicit request
      const cam = $("#shotCam");
      const res = await call(D.view.action, cam ? { camera: cam.value } : {}, { history: keep, confirmed: D.view.access === "explicit" });
      const img = (res.content || []).find((c) => c.type === "image");
      if (img) {
        shot.src = "data:" + img.mime_type + ";base64," + img.data; shot.hidden = false; $("#shotEmpty")?.remove();
        if (lbSource === shot) lbImg.src = shot.src;
        state.textContent = new Date().toLocaleTimeString() + " · " + res.duration_ms + " ms";
        if (keep) loadHistory();
      } else state.textContent = "Error: " + (res.error || "no image");
      return res;
    } finally { busy = false; }
  }
  $("#shotBtn").addEventListener("click", () => refreshShot(true));
  $("#shotFull").addEventListener("click", () => { if (!shot.hidden) openLightbox(shot, "screen of " + D.id); });
  // Sequential refresh: the next frame is requested only after the previous one arrived, so a slow
  // device is never flooded. Only while the tab is visible; errors back off to 3 s.
  let token = 0;
  async function loop(my) {
    while (my === token) {
      const t0 = Date.now(), mode = sel.value;
      let wait = 1000;
      if (document.visibilityState === "visible") {
        let res;
        try { res = await refreshShot(false); } catch (err) { res = { ok: false, error: String(err) }; state.textContent = "Error: " + err; }
        if (my !== token) break;
        if (res && res.auth) { sel.value = "0"; break; }
        const period = mode === "live" ? 0 : Number(mode) * 1000;
        wait = res && !res.ok ? Math.max(period, 3000) : Math.max(150, period - (Date.now() - t0));
      }
      await new Promise((r) => setTimeout(r, wait));
    }
  }
  sel.value = "0"; // browsers may restore the previous choice on reload; always start off
  sel.addEventListener("change", () => { token++; if (sel.value !== "0") loop(token); });
}

// -- actions -----------------------------------------------------------------------------------
// Optional hints (docs/PROTOCOL.md section 3.1): per argument in input_schema.properties[name].ui
// ({widget, unit, step}) or for the whole action in a.ui ({group, widget, unit, label, order}).
function fieldFor(name, spec, required, actionUi) {
  const ui = spec.ui || {};
  const unit = ui.unit || (actionUi && actionUi.unit) || "";
  const widget = ui.widget || (actionUi && actionUi.widget) || "";
  // "voltage_v" with unit V reads "Voltage (V)": drop a name suffix that only repeats the unit
  const shortName = unit && name.toLowerCase().endsWith("_" + unit.toLowerCase()) ? name.slice(0, -unit.length - 1) : name;
  const label = el("label", {}, human(shortName) + (unit ? " (" + unit + ")" : "") + (required ? " *" : ""));
  let input;
  const isNum = spec.type === "integer" || spec.type === "number";
  if (Array.isArray(spec.enum)) {
    input = el("select", { "data-name": name, "data-type": spec.type || "string" });
    if (!required && spec.default === undefined) input.append(el("option", { value: "" }, "—"));
    for (const v of spec.enum) input.append(el("option", { value: String(v), selected: spec.default === v }, String(v)));
  } else if (spec.type === "boolean" && widget === "toggle") {
    // Optional toggles start "unchanged" (indeterminate) and are sent only once clicked, so that
    // e.g. changing a voltage does not also switch an output on or off.
    input = el("input", { type: "checkbox", "data-name": name, "data-type": "check", checked: spec.default === true, title: "unchanged until you click it" });
    if (!required && spec.default === undefined) input.indeterminate = true;
    else input.dataset.touched = "1";
    const state = el("span", { class: "mut" }, input.indeterminate ? "unchanged" : input.checked ? "on" : "off");
    input.addEventListener("change", () => { input.dataset.touched = "1"; input.title = ""; state.textContent = input.checked ? "on" : "off"; });
    label.append(el("span", { class: "slider" }, input, state));
    label.title = spec.description || "";
    return label;
  } else if (spec.type === "boolean") {
    input = el("select", { "data-name": name, "data-type": "boolean" }, el("option", { value: "" }, "—"), el("option", { value: "true", selected: spec.default === true }, "yes"), el("option", { value: "false", selected: spec.default === false }, "no"));
  } else if (isNum && widget === "slider" && spec.minimum != null && spec.maximum != null) {
    const step = ui.step || (spec.type === "integer" ? 1 : "any");
    input = el("input", { type: "number", "data-name": name, "data-type": spec.type, step, min: spec.minimum, max: spec.maximum, value: spec.default, style: "width:7em" });
    const range = el("input", { type: "range", min: spec.minimum, max: spec.maximum, step: step === "any" ? (spec.maximum - spec.minimum) / 1000 : step, value: spec.default ?? spec.minimum, style: "width:12em" });
    range.addEventListener("input", () => { input.value = range.value; });
    input.addEventListener("input", () => { range.value = input.value; });
    label.append(el("span", { class: "slider" }, range, input));
    label.title = spec.description || "";
    return label;
  } else if (isNum) {
    input = el("input", { type: "number", "data-name": name, "data-type": spec.type, step: ui.step || (spec.type === "integer" ? 1 : "any"), min: spec.minimum, max: spec.maximum, value: spec.default, style: "width:8em" });
  } else if (spec.type === "object" || spec.type === "array") {
    input = el("textarea", { "data-name": name, "data-type": "json", rows: 2, cols: 24, placeholder: "JSON" });
  } else {
    input = el("input", { type: "text", class: "mono", "data-name": name, "data-type": "string", value: spec.default ?? "", style: "width:12em" });
  }
  label.title = (spec.description || "") + (spec.minimum != null || spec.maximum != null ? " [" + (spec.minimum ?? "") + " … " + (spec.maximum ?? "") + "]" : "");
  label.append(input);
  return label;
}
function collect(form) {
  const args = {};
  for (const inp of form.querySelectorAll("[data-name]")) {
    const t = inp.dataset.type;
    if (t === "check") { if (inp.dataset.touched) args[inp.dataset.name] = inp.checked; continue; }
    const v = inp.value.trim();
    if (v === "") continue;
    args[inp.dataset.name] = t === "integer" ? parseInt(v, 10) : t === "number" ? Number(v) : t === "boolean" ? v === "true" : t === "json" ? JSON.parse(v) : v;
  }
  return args;
}
const ACCESS = {
  explicit: ["explicit", "warn", "Protected: runs only after an explicit confirmation. Claude needs confirm: true, which it may only use when you asked for exactly this."],
  dashboard: ["dashboard only", "warn", "Only a person in this dashboard can run this; Claude is refused."],
  none: ["on the device only", "", "Cannot be run through benchlink; listed for information."],
};
function actionForm(a) {
  const schema = a.input_schema || {};
  const req = new Set(schema.required || []);
  const props = Object.entries(schema.properties || {});
  const access = a.access || "normal";
  const blocked = (a.mutating && D.read_only) || access === "none";
  const why = access === "none" ? "only on the device itself" : a.mutating && D.read_only ? "device is read-only" : !D.online ? "device is offline" : "";
  const btn = el("button", { class: a.mutating ? "" : "primary", disabled: blocked || !D.online, title: why }, "Run");
  const fields = props.length ? el("div", { class: "fields" }, ...props.map(([n, s]) => fieldFor(n, s, req.has(n), props.length === 1 ? a.ui : null))) : null;
  const badges = el("span", { class: "badges" },
    a.mutating && D.grouped ? el("span", { class: "badge", title: "changes the instrument" }, "changes") : null,
    ACCESS[access] ? el("span", { class: "badge " + ACCESS[access][1], title: ACCESS[access][2] }, ACCESS[access][0]) : null,
    a.access_default ? el("span", { class: "badge", title: "You changed who may run this (Manage device → Who may run what); the device's own level is " + a.access_default + "." }, access === "normal" ? "free (your setting)" : "your setting") : null);
  const inline = el("div", { class: "inline-result" });
  const form = el("form", { class: "act" + (access === "none" ? " off" : ""), "data-action": a.name },
    el("div", { class: "top" }, el("h3", {}, (a.ui && a.ui.label) || human(a.name), " ", el("span", { class: "name mono" }, a.name), " ", badges), props.length ? null : btn),
    a.description ? el("p", { class: "desc", title: "click to show all", onclick: (ev) => ev.currentTarget.classList.toggle("full") }, a.description) : null, fields, props.length ? btn : null, inline);
  form.addEventListener("submit", async (ev) => {
    ev.preventDefault();
    let args;
    try { args = collect(form); } catch (err) { logResult(a.name, {}, { ok: false, error: "invalid JSON in a field", content: [], duration_ms: 0 }); return; }
    let confirmed = false;
    if (access === "explicit") {
      if (!confirm("'" + a.name + "' is protected (explicit confirmation).\n\nRun it with " + JSON.stringify(args) + "?")) return;
      confirmed = true;
    } else if (a.confirm && !confirm("Run '" + a.name + "'?" + (a.mutating ? " It changes the instrument." : ""))) return;
    btn.disabled = true; btn.textContent = "Running…";
    try {
      const res = await call(a.name, args, { confirmed });
      if (a.ui && a.ui.widget === "readout") { inline.textContent = ""; inline.append(renderContent(res, a.name)); }
      else logResult(a.name, args, res);
      if (res.ok && !a.mutating) loadHistory();
    } finally { btn.disabled = blocked || !D.online; btn.textContent = "Run"; }
  });
  return form;
}
// -- panels: controls built from the device's traits (worker/src/panels.ts) -----------------------
const panels = BLP.panelsFor(D);
const covered = new Set(panels.flatMap((p) => BLP.covers(p)));
if (panels.length) {
  $("#panelsBox").hidden = false;
  for (const p of panels) $("#panels").append(BLP.render(p, D, { log: logResult }));
}

const shown = D.actions.filter((a) => a.name !== "emergency_stop" && a.name !== (D.view && D.view.action));
D.grouped = shown.some((a) => a.ui && a.ui.group);
if (D.grouped) {
  // Groups from the manifest, in the order of their first action (ui.order sorts inside a group).
  const groups = new Map();
  for (const a of shown) { const g = (a.ui && a.ui.group) || "Other"; if (!groups.has(g)) groups.set(g, []); groups.get(g).push(a); }
  if (groups.has("Other")) { const o = groups.get("Other"); groups.delete("Other"); groups.set("Other", o); }
  for (const [g, list] of groups) {
    list.sort((x, y) => ((x.ui && x.ui.order) ?? 0) - ((y.ui && y.ui.order) ?? 0));
    const box = el("div");
    for (const a of list) box.append(actionForm(a));
    // a group whose actions all have a panel above starts folded
    const inPanel = list.every((a) => covered.has(a.name));
    $("#actGroups").append(el("details", { class: "group", open: !inPanel }, el("summary", {}, g, " ", el("span", { class: "mut" }, "(" + list.length + ")"), inPanel ? el("span", { class: "mut" }, " · also in Controls") : null), box));
  }
  for (const g of ["#actRead", "#actWrite"]) $(g).closest("details").hidden = true;
} else {
  for (const a of shown) $(a.mutating ? "#actWrite" : "#actRead").append(actionForm(a));
  for (const g of ["#actRead", "#actWrite"]) {
    const box = $(g); if (!box) continue;
    const n = box.querySelectorAll("form").length;
    box.closest("details").querySelector(".count").textContent = "(" + n + ")";
    if (!n) box.closest("details").hidden = true;
  }
}

// -- SCPI console ------------------------------------------------------------------------------
if ($("#scpiForm")) {
  const out = $("#console"), inp = $("#scpiCmd");
  const hist = []; let hi = 0;
  const isQuery = (c) => c.split(";").every((p) => p.trim() && p.trim().split(/\s+/)[0].endsWith("?"));
  async function send(cmd) {
    if (!cmd) return;
    if (D.read_only && !isQuery(cmd)) { out.append(el("div", { class: "bad" }, "> " + cmd + "\nrefused: device is read-only (queries only)")); return; }
    hist.push(cmd); hi = hist.length;
    out.append(el("div", { class: "mono" }, "> " + cmd));
    const res = await call("scpi", { command: cmd });
    const node = el("div");
    if (!res.ok) node.append(el("span", { class: "bad" }, res.error || "error"));
    for (const c of res.content || []) {
      if (c.type === "text") node.append(el("span", { class: "mono" }, c.text));
      else if (c.type === "image") node.append(el("img", { src: "data:" + c.mime_type + ";base64," + c.data, style: "max-width:100%", "data-zoom": true }));
      else node.append(el("span", { class: "mono" }, JSON.stringify(c.data)));
    }
    out.append(node); out.scrollTop = out.scrollHeight;
  }
  $("#scpiForm").addEventListener("submit", (ev) => { ev.preventDefault(); const c = inp.value.trim(); inp.value = ""; send(c); });
  inp.addEventListener("keydown", (ev) => {
    if (ev.key === "ArrowUp" && hi > 0) { inp.value = hist[--hi]; ev.preventDefault(); }
    if (ev.key === "ArrowDown") { hi = Math.min(hist.length, hi + 1); inp.value = hist[hi] || ""; ev.preventDefault(); }
  });
  for (const b of document.querySelectorAll("[data-scpi]")) b.addEventListener("click", () => send(b.dataset.scpi));
}

// -- telemetry ---------------------------------------------------------------------------------
// The page keeps the samples of the chosen window and asks only for newer ones (since_ms), so a
// tab left open reads just the newest rows. Long windows come bucketed and are reloaded whole.
const tele = $("#tele");
if (tele) {
  // gen: bumped when the window changes, so an answer for the old window is thrown away;
  // again: a full reload was asked for while a request was running.
  const POINT_BUDGET = 1500; // points per chart
  const T = { win: 15, pts: {}, lastT: 0, bucketed: false, busy: false, gen: 0, again: false };
  const units = Object.fromEntries((D.telemetry || []).map((c) => [c.name, c]));
  const fmtNum = (v) => { if (v == null || !isFinite(v)) return "–"; const a = Math.abs(v); return a !== 0 && (a < 1e-3 || a >= 1e6) ? v.toExponential(3) : String(Number(v.toPrecision(4))); };
  const clock = (ms, secs) => new Date(ms).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: secs ? "2-digit" : undefined });
  function chart(name, pts, from, to) {
    const W = 540, H = 180, L = 56, R = 10, TP = 22, B = 22;
    const ns = "http://www.w3.org/2000/svg";
    const svg = document.createElementNS(ns, "svg");
    svg.setAttribute("viewBox", "0 0 " + W + " " + H); svg.setAttribute("class", "plot tplot");
    const add = (tag, a, text) => { const n = document.createElementNS(ns, tag); for (const k in a) n.setAttribute(k, a[k]); if (text != null) n.textContent = text; svg.append(n); return n; };
    const c = units[name] || {};
    add("text", { x: L, y: 15, "font-size": 13, fill: "currentColor", "font-weight": 600 }, (c.label || name) + (c.unit ? " [" + c.unit + "]" : ""));
    // min/max in a loop: spreading a long series into Math.min/max can overflow the call stack
    let vmin = Infinity, vmax = -Infinity;
    for (const p of pts) for (const x of [p.v, p.lo, p.hi]) if (x != null && isFinite(x)) { if (x < vmin) vmin = x; if (x > vmax) vmax = x; }
    if (vmin === Infinity) { add("text", { x: W / 2, y: H / 2, "font-size": 12, fill: "currentColor", "text-anchor": "middle", opacity: 0.6 }, "no data in this window"); return svg; }
    if (vmin === vmax) { const d = Math.abs(vmin) * 0.05 || 1; vmin -= d; vmax += d; }
    const pad = (vmax - vmin) * 0.08; vmin -= pad; vmax += pad;
    const x = (t) => L + ((t - from) / (to - from || 1)) * (W - L - R);
    const y = (v) => H - B - ((v - vmin) / (vmax - vmin)) * (H - B - TP);
    add("rect", { x: L, y: TP, width: W - L - R, height: H - B - TP, fill: "none", stroke: "currentColor", "stroke-opacity": 0.2 });
    const band = pts.filter((p) => p.lo != null && p.hi != null);
    if (band.length) add("polygon", { points: band.map((p) => x(p.t).toFixed(1) + "," + y(p.hi).toFixed(1)).concat(band.slice().reverse().map((p) => x(p.t).toFixed(1) + "," + y(p.lo).toFixed(1))).join(" "), fill: "#2f6fd6", "fill-opacity": 0.2 });
    // a gap longer than 3 sample spacings (or 30 s) breaks the line
    let seg = [], prev = null;
    const gap = Math.max(30000, (to - from) / 200);
    const flush = () => { if (seg.length) add("polyline", { points: seg.join(" "), fill: "none", stroke: "#2f6fd6", "stroke-width": 1.5 }); seg = []; };
    for (const p of pts) {
      if (p.v == null || !isFinite(p.v)) { flush(); prev = null; continue; }
      if (prev && p.t - prev > gap) flush();
      seg.push(x(p.t).toFixed(1) + "," + y(p.v).toFixed(1)); prev = p.t;
    }
    flush();
    add("text", { x: L - 4, y: TP + 9, "font-size": 11, fill: "currentColor", "text-anchor": "end" }, fmtNum(vmax));
    add("text", { x: L - 4, y: H - B, "font-size": 11, fill: "currentColor", "text-anchor": "end" }, fmtNum(vmin));
    const secs = to - from <= 3600_000;
    add("text", { x: L, y: H - 5, "font-size": 11, fill: "currentColor" }, clock(from, secs));
    add("text", { x: W - R, y: H - 5, "font-size": 11, fill: "currentColor", "text-anchor": "end" }, clock(to, secs));
    return svg;
  }
  function draw() {
    const to = Date.now(), from = to - T.win * 60000;
    const box = $("#teleCharts"); box.textContent = "";
    const names = [...new Set([...(D.telemetry || []).map((c) => c.name), ...Object.keys(T.pts)])];
    for (const n of names) box.append(chart(n, (T.pts[n] || []).filter((p) => p.t >= from), from, to));
  }
  function readouts(latest) {
    if (!latest) return;
    const box = tele.querySelector(".tele");
    box.querySelector(".placeholder")?.remove();
    for (const [k, v] of Object.entries(latest.values)) {
      let rd = box.querySelector('[data-ch="' + CSS.escape(k) + '"]');
      if (!rd) {
        // first sample after the page was rendered: create the readout
        if (box.children.length >= 12) continue;
        const c = units[k] || {};
        rd = el("div", { class: "rd", "data-ch": k }, el("b", {}, "", c.unit ? el("small", {}, c.unit) : null), el("span", {}, c.label || k));
        box.append(rd);
      }
      const b = rd.querySelector("b");
      b.firstChild.textContent = fmtNum(v) + (b.children.length ? " " : "");
    }
    $("#teleAge").textContent = "newest sample " + new Date(latest.t).toLocaleTimeString();
  }
  async function load(full) {
    if (T.busy) { if (full) T.again = true; return; }
    T.busy = true;
    const gen = T.gen;
    try {
      const incremental = !full && !T.bucketed && T.lastT > 0;
      const q = "minutes=" + T.win + "&max_points=" + POINT_BUDGET + (incremental ? "&since_ms=" + T.lastT : "");
      const r = await fetch("/dashboard/api/telemetry/" + encodeURIComponent(D.id) + "?" + q);
      if (!r.ok) return;
      const data = await r.json();
      if (gen !== T.gen) return; // the window changed meanwhile
      const from = Date.parse(data.from);
      if (!incremental) { T.pts = {}; T.bucketed = false; }
      for (const [name, s] of Object.entries(data.channels)) {
        const arr = T.pts[name] || (T.pts[name] = []);
        if (s.t_s) s.t_s.forEach((t, i) => { const ms = from + t * 1000; arr.push({ t: ms, v: s.v[i] }); if (ms > T.lastT) T.lastT = ms; });
        else { T.bucketed = true; s.v_mean.forEach((v, i) => arr.push({ t: from + (s.t0_s + (i + 0.5) * s.bucket_s) * 1000, v, lo: s.v_min[i], hi: s.v_max[i] })); }
      }
      if (T.bucketed) T.lastT = Date.now();
      const cut = Date.now() - T.win * 60000;
      for (const n in T.pts) T.pts[n] = T.pts[n].filter((p) => p.t >= cut);
      // Incremental updates add raw samples; once a series outgrows the point budget, reload the
      // whole window, which the hub then returns as min/max/mean buckets.
      if (!T.bucketed && Object.values(T.pts).some((a) => a.length > POINT_BUDGET)) T.again = true;
      readouts(data.latest);
      draw();
    } catch {} finally {
      T.busy = false;
      if (T.again || gen !== T.gen) { T.again = false; load(true); }
    }
  }
  // the 5 s device-status poll below keeps the live values current even when the history is
  // bucketed and only reloaded once a minute
  D.updateReadouts = readouts;
  $("#teleWin").value = "15";
  $("#teleWin").addEventListener("change", (ev) => { T.win = Number(ev.target.value); T.gen++; T.lastT = 0; T.bucketed = false; load(true); });
  load(true);
  let n = 0;
  setInterval(() => {
    if (document.visibilityState !== "visible") return;
    n++;
    if (T.bucketed) { if (n % 12 === 0) load(true); } // long windows: every minute
    else load(false);
  }, 5000);
}

// -- device state and newest warning/alarm, refreshed every 2 s while the tab is visible ----------
// (one poll shared with the panels)
BLP.live(D.id, (d) => {
  renderAlert($("#devAlert"), d.last_alert);
  if (D.updateReadouts && d.telemetry_latest) D.updateReadouts(d.telemetry_latest);
  $(".devhead .dot").classList.toggle("on", d.online);
});

// -- measurement history ----------------------------------------------------------------------
const KIND = { image: "screenshot", waveform: "waveform", json: "data", text: "text" };
function renderHistory(list) {
  const body = $("#histBody");
  body.textContent = "";
  if (!list.length) { body.append(el("tr", {}, el("td", { colspan: 6, class: "mut" }, "Nothing yet. Screenshots taken with the button and results of reading actions (yours and Claude's) are kept here."))); return; }
  for (const h of list) {
    const when = new Date(h.ts);
    const preview = h.kind === "image"
      ? el("img", { src: imgUrl(h.id), loading: "lazy", alt: "screenshot " + when.toLocaleString(), "data-zoom": true, "data-caption": h.action + " · " + when.toLocaleString() + " · " + h.caller })
      : el("span", { class: "mono mut" }, h.preview);
    const view = el("button", { type: "button", onclick: () => showHistory(h.id) }, "View");
    const dl = el("a", { href: h.kind === "image" ? imgUrl(h.id) : "/dashboard/api/history/" + encodeURIComponent(D.id) + "/" + h.id, target: "_blank", rel: "noopener" }, h.kind === "image" ? "Open" : "JSON");
    body.append(el("tr", {},
      el("td", { class: "nw", title: h.ts }, when.toLocaleString()),
      el("td", {}, el("b", {}, human(h.action)), h.args && h.args !== "{}" ? el("div", { class: "mono mut args", title: h.args }, h.args) : null),
      el("td", {}, el("span", { class: "badge" }, KIND[h.kind] || h.kind)),
      el("td", { class: "mut" }, h.caller),
      el("td", { class: "pv", title: h.kind === "image" ? "" : h.preview }, preview),
      el("td", { class: "nw" }, view, " ", dl)));
  }
}
async function loadHistory() {
  try {
    const r = await fetch("/dashboard/api/history/" + encodeURIComponent(D.id));
    if (r.ok) renderHistory(await r.json());
  } catch {}
}
async function showHistory(hid) {
  const box = $("#histView");
  box.textContent = "loading…";
  let h;
  try {
    const r = await fetch("/dashboard/api/history/" + encodeURIComponent(D.id) + "/" + hid);
    if (!r.ok) throw new Error("HTTP " + r.status);
    h = await r.json();
  } catch (err) { box.textContent = "Could not load entry " + hid + ": " + err.message; return; }
  box.textContent = "";
  box.append(el("div", { class: "top" }, el("b", {}, human(h.action)), " ", el("span", { class: "mut" }, new Date(h.ts).toLocaleString() + " · " + h.caller + " · " + h.args), " ",
    el("button", { type: "button", onclick: () => { box.textContent = ""; } }, "Close")), renderContent({ ok: true, content: h.content }, h.action + " · " + new Date(h.ts).toLocaleString()));
  box.scrollIntoView({ block: "nearest", behavior: "smooth" });
}
renderHistory(D.history);
`;

function keyRows(keys: KeyRow[], csrf: string): string {
  const active = keys.filter((k) => !k.revoked_at);
  if (!active.length) return `<tr><td colspan="5" class="bad">No active key: the device cannot connect. Create one below.</td></tr>`;
  // Newest first. Several active keys are allowed so a key can be replaced without downtime; the
  // older ones are highlighted as a reminder to revoke them once the agent uses the newest key.
  return active
    .map(
      (k, i) => `<tr${i > 0 ? ` class="oldkey" title="An older key: revoke it once the agent uses the newest key."` : ""}>
<td><code>${e(k.key_prefix)}…</code>${i > 0 ? ` <span class="badge bad">older key</span>` : ` <span class="badge">newest</span>`}</td>
<td class="nw">${e(k.created_at.slice(0, 16).replace("T", " "))}</td><td>${e(k.created_by)}</td><td class="nw">used ${e(ago(k.last_used_at))}</td>
<td><form class="inline" method="post" action="/dashboard/keys/revoke"><input type="hidden" name="csrf" value="${e(csrf)}"><input type="hidden" name="return_to" value="device">
<input type="hidden" name="key_id" value="${e(k.id)}"><button onclick="return confirm('Revoke this key? The device is disconnected immediately if it uses it.')">Revoke</button></form></td></tr>`,
    )
    .join("");
}

const ACCESS_ORDER: Access[] = ["normal", "explicit", "dashboard", "none"];
const ACCESS_LABEL: Record<Access, string> = {
  normal: "Claude freely",
  explicit: "Claude only when you ask",
  dashboard: "only you, in the dashboard",
  none: "nobody (off)",
};

/** A camera's picture mode: only on request (explicit), freely (normal), or off (none). */
function cameraMode(spec: ActionSpec, csrf: string, idField: string): string {
  const current = spec.access ?? "normal";
  const floor = spec.access_min ?? spec.access_default ?? spec.access ?? "normal";
  const modes: [Access, string, string][] = [
    ["explicit", "Only when you ask", "Claude takes a picture only when you ask for one in the conversation."],
    ["normal", "Free", "Claude takes pictures whenever it wants to, e.g. while it debugs something for a long time."],
    ["none", "Off", "Nobody can take pictures through benchlink."],
  ];
  const buttons = modes
    .filter(([a]) => ACCESS_ORDER.indexOf(a) >= ACCESS_ORDER.indexOf(floor))
    .map(
      ([a, label, title]) =>
        `<form class="inline" method="post" action="/dashboard/devices/access">${csrf}${idField}<input type="hidden" name="return_to" value="device"><input type="hidden" name="action" value="${e(spec.name)}"><input type="hidden" name="access" value="${a}"><button title="${e(title)}"${a === current ? ` class="primary" disabled` : ""}>${label}</button></form>`,
    )
    .join(" ");
  return `<div class="shotbar" id="camMode"><span class="mut">Pictures for Claude:</span> ${buttons}</div>`;
}

/** Devices with several cameras: which one the view uses (capture's `camera` argument). */
function cameraChoice(spec: ActionSpec): string {
  const cam = spec.input_schema?.properties?.camera;
  const names = Array.isArray(cam?.enum) ? cam.enum.filter((x): x is string => typeof x === "string") : [];
  if (names.length < 2) return "";
  return `<label class="mut">Camera <select id="shotCam">${names.map((n) => `<option>${e(n)}</option>`).join("")}</select></label>`;
}

/** Who may run what: the owner's level per action, within what the device allows. */
function accessTable(actions: ActionSpec[], csrf: string, idField: string): string {
  const rows = actions
    .filter((a) => a.name !== "emergency_stop")
    .map((a) => {
      const current = a.access ?? "normal";
      const declared = a.access_default ?? current;
      const floor = a.access_min ?? declared;
      const options = ACCESS_ORDER.filter((x) => ACCESS_ORDER.indexOf(x) >= ACCESS_ORDER.indexOf(floor))
        .map((x) => `<option value="${x === declared ? "default" : x}"${x === current ? " selected" : ""}>${ACCESS_LABEL[x]}${x === declared ? " (device default)" : ""}</option>`)
        .join("");
      return `<tr><td class="mono">${e(a.name)}</td><td><form class="inline" method="post" action="/dashboard/devices/access">${csrf}${idField}<input type="hidden" name="return_to" value="device"><input type="hidden" name="action" value="${e(a.name)}">
<select name="access">${options}</select> <button>Set</button></form>${a.access_default ? ` <span class="badge">your setting</span>` : ""}</td></tr>`;
    })
    .join("");
  if (!rows) return "";
  return `<h3 style="font-size:14px">Who may run what</h3>
<p class="mut" style="font-size:12px;margin-top:-4px">Stricter than the device's own level is always possible; looser only as far as the device allows (e.g. a camera's free mode). Changes are in the audit log. The emergency stop is always allowed.</p>
<div class="scroll"><table>${rows}</table></div>`;
}

export function devicePage(d: DevicePageData): string {
  const m = d.manifest;
  const dev = d.device;
  const actions = m?.actions ?? [];
  // The picture view: a screenshot action (instruments) or a camera's capture (camera/1)
  const viewSpec = actions.find((a) => a.name === "screenshot") ?? (m?.traits?.includes("camera/1") ? actions.find((a) => a.name === "capture") : undefined);
  const hasShot = !!viewSpec;
  const isCamera = viewSpec?.name === "capture";
  const view = viewSpec ? { action: viewSpec.name, access: viewSpec.access ?? "normal" } : null;
  const word = isCamera
    ? { title: "Camera", take: "Take picture", noun: "picture", nouns: "Pictures", alt: "picture" }
    : { title: "Screen", take: "Take screenshot", noun: "screenshot", nouns: "Screenshots", alt: "screen" };
  const csrf = `<input type="hidden" name="csrf" value="${e(d.csrf)}">`;
  const idField = `<input type="hidden" name="device_id" value="${e(dev.id)}">`;
  const lastImage = d.history.find((h) => h.kind === "image");
  const data = {
    id: dev.id, csrf: d.csrf, online: dev.online, read_only: dev.read_only, actions, history: d.history,
    telemetry: m?.telemetry ?? [], telemetry_latest: d.telemetry_latest, last_alert: d.last_alert, traits: m?.traits ?? [], view,
  };
  const hasTelemetry = !!(m?.telemetry?.length || d.telemetry_latest);
  const activeKeys = d.keys.filter((k) => !k.revoked_at).length;

  const head = `<section class="devhead"><div class="grow">
<h2><span class="dot ${dev.online ? "on" : ""}"></span>${e(dev.id)}${dev.label ? ` <span class="mut" style="font-size:15px;font-weight:400">${e(dev.label)}</span>` : ""}
${dev.read_only ? `<span class="badge warn" title="Actions that change the instrument are refused">read-only</span>` : `<span class="badge">read/write</span>`}
${activeKeys > 1 ? `<span class="badge warn">${activeKeys} active keys</span>` : ""}
${(m?.traits ?? []).map((t) => `<span class="badge" title="trait: a shared convention this device follows (docs/ROADMAP.md)">${e(t)}</span>`).join("")}</h2>
<div class="mut">${dev.online ? `<span class="ok">online</span>${dev.connected_since ? ` since ${e(ago(dev.connected_since))}` : ""}` : `<span class="bad">offline</span> · seen ${e(ago(dev.last_seen))}`}
· ${e(m ? `${m.vendor} ${m.model}` : "never connected")}${m?.kind ? ` · ${e(m.kind)}` : ""}${dev.agent_version ? ` · agent ${e(dev.agent_version)}` : ""}</div>
${m?.description ? `<div class="mut" style="margin-top:4px">${e(m.description)}</div>` : ""}
${dev.online ? "" : `<p class="bad" style="margin:8px 0 0">The device is offline; actions fail until its agent reconnects.</p>`}
<div id="devAlert" style="margin-top:8px">${alertHtml(d.last_alert)}</div>
</div>
<form id="estop" method="post" action="/dashboard/estop">${csrf}${idField}<input type="hidden" name="return_to" value="device"><button class="stop big">EMERGENCY STOP</button></form>
</section>`;

  const screen = hasShot
    ? `<section><h2>${word.title}</h2>${isCamera ? cameraMode(viewSpec!, csrf, idField) : ""}
<div class="screen">${lastImage ? "" : `<span id="shotEmpty" class="empty">No ${word.noun} yet: press “${word.take}”.</span>`}
<img id="shot" alt="${word.alt} of ${e(dev.id)}" data-zoom data-caption="${word.alt} of ${e(dev.id)}"${lastImage ? ` src="/dashboard/history/${encodeURIComponent(dev.id)}/${lastImage.id}/image"` : " hidden"}></div>
<div class="shotbar"><button id="shotBtn" class="primary" ${dev.online && view?.access !== "none" ? "" : "disabled"}>${word.take}</button>${cameraChoice(viewSpec!)}
<label class="mut" title="Refreshes only while this tab is visible. Auto-refreshed frames are not kept in the history.">Auto-refresh
<select id="shotAuto" ${dev.online ? "" : "disabled"}><option value="0">off</option><option value="1">every 1 s</option><option value="2">every 2 s</option><option value="5">every 5 s</option><option value="10">every 10 s</option><option value="live" title="as fast as the device delivers">live</option></select></label>
<button id="shotFull" type="button" title="Show the screen full size (click the picture or press Esc to close)">⤢ Full screen</button>
<span id="shotState" class="mut">${lastImage ? `last kept ${word.noun}: ${e(ago(lastImage.ts))}` : ""}</span></div>
<p class="mut" style="font-size:12px;margin:6px 0 0">Click the picture to enlarge it. ${word.nouns} taken with the button are kept in the history; auto-refreshed frames are not.</p></section>`
    : "";

  const telemetry = hasTelemetry
    ? `<section id="tele"><h2>Live values</h2>
<div class="tele">${readoutsHtml(d.telemetry_latest, m?.telemetry ?? [], 12) || `<span class="mut placeholder">No telemetry received yet.</span>`}</div>
<div class="shotbar"><label class="mut">Window <select id="teleWin"><option value="5">5 min</option><option value="15" selected>15 min</option><option value="60">1 h</option><option value="360">6 h</option><option value="1440">24 h</option></select></label>
<span id="teleAge" class="mut">${d.telemetry_latest ? `newest sample ${e(ago(d.telemetry_latest.t))}` : ""}</span></div>
<div id="teleCharts" class="teleCharts"></div>
<p class="mut" style="font-size:12px;margin:6px 0 0">Updates every 5 s while this tab is visible. Claude reads the same data with <code>get_telemetry</code>.</p></section>`
    : "";

  const actionsBox = `<section><h2>Actions</h2>
${actions.length ? "" : `<p class="mut">No manifest yet: the device has never connected.</p>`}
<div id="actGroups"></div>
<details class="group" open><summary>Read / measure <span class="count mut"></span></summary><div id="actRead"></div></details>
<details class="group"${dev.read_only ? "" : " open"}><summary>Changes the instrument <span class="count mut"></span>${dev.read_only ? ` <span class="badge warn">refused: read-only</span>` : ""}</summary><div id="actWrite"></div></details>
${
  m?.supports_scpi
    ? `<details class="group"><summary>Advanced: SCPI console</summary><div id="console" class="mono"></div>
<form id="scpiForm"><input id="scpiCmd" type="text" class="mono" style="width:60%" placeholder="*IDN?   (↑/↓ history)" autocomplete="off" ${dev.online ? "" : "disabled"}> <button>Send</button>
<button type="button" data-scpi="*IDN?">*IDN?</button> <button type="button" data-scpi=":SYSTem:ERRor?">:SYST:ERR?</button></form>
<p class="mut" style="font-size:12px">Raw commands go straight to the instrument${dev.read_only ? "; read-only: queries (ending in ?) only" : ""}.</p></details>`
    : ""
}
</section>
`;
  const controls = `<section id="panelsBox" hidden><h2>Controls</h2><div id="panels" class="panels"></div></section>`;
  const output = `<section><details id="outputBox" open><summary><h2 style="display:inline">Output</h2></summary><div id="log"><p class="mut placeholder">Results of actions appear here.</p></div></details></section>`;

  const history = `<section><h2>Measurement history</h2>
<p class="mut" style="margin-top:-6px;font-size:12px">The last 100 results of reading actions, from the dashboard and from Claude.</p>
<div class="scroll"><table class="hist"><thead><tr><th>Time</th><th>Action</th><th>Type</th><th>By</th><th>Preview</th><th></th></tr></thead><tbody id="histBody"></tbody></table></div>
<div id="histView"></div></section>`;

  const audit = d.audit
    .map(
      (a) => `<tr><td class="mono nw">${e(a.ts.slice(5, 19).replace("T", " "))}</td><td>${e(a.caller)}</td><td class="nw"><b>${e(a.action)}</b></td>
<td class="mono wrap">${e(a.args.slice(0, 100))}</td><td class="wrap ${a.ok ? "ok" : "bad"}">${a.ok ? "ok" : e((a.error ?? "error").slice(0, 160))}</td><td class="num">${a.duration_ms} ms</td></tr>`,
    )
    .join("");
  const events = d.events
    .map(
      (ev) =>
        `<tr><td class="mono nw">${e(ev.ts.slice(5, 19).replace("T", " "))}</td><td class="lv-${e(ev.level ?? "info")}">${e(ev.level ?? "info")}</td><td>${e(ev.name)}</td><td class="mono wrap">${e(JSON.stringify(ev.data).slice(0, 200))}</td></tr>`,
    )
    .join("");

  const manage = `<details class="section"${d.flash ? " open" : ""}><summary>Manage device: keys, access, delete</summary>
<h3 style="font-size:14px">Access</h3>
<form method="post" action="/dashboard/devices/readonly">${csrf}${idField}<input type="hidden" name="return_to" value="device"><input type="hidden" name="read_only" value="${dev.read_only ? "0" : "1"}">
${dev.read_only ? "<b>Read-only</b>: Claude and this page can only read." : "<b>Read/write</b>: Claude and this page may change the instrument."}
<button>${dev.read_only ? "Allow writes" : "Make read-only"}</button></form>
${accessTable(actions, csrf, idField)}
<h3 style="font-size:14px">Device keys</h3>
<div class="scroll"><table><tr><th>Key</th><th>Created (UTC)</th><th>By</th><th>Last used</th><th></th></tr>${keyRows(d.keys, d.csrf)}</table></div>
<form method="post" action="/dashboard/keys/new" style="margin-top:8px">${csrf}${idField}<input type="hidden" name="return_to" value="device"><button>New key</button>
<span class="mut" style="font-size:12px">The old key keeps working until you revoke it, so the agent can be switched without downtime.</span></form>
<h3 style="font-size:14px">Delete</h3>
<form method="post" action="/dashboard/devices/delete">${csrf}${idField}<button onclick="return confirm('Delete device ${e(dev.id)}, its keys and its history?')">Delete device</button>
<span class="mut" style="font-size:12px">Removes the device, its keys and its measurement history. The audit log is kept.</span></form>
</details>
<details class="section"><summary>Recent requests and events</summary>
<div class="scroll"><table><tr><th>Time (UTC)</th><th>Caller</th><th>Action</th><th>Args</th><th>Result</th><th>Duration</th></tr>${audit || `<tr><td colspan="6" class="mut">No requests yet.</td></tr>`}</table></div>
${events ? `<div class="scroll" style="margin-top:12px"><table><tr><th>Time (UTC)</th><th>Level</th><th>Event</th><th>Data</th></tr>${events}</table></div>` : ""}
<p><a href="/activity?device=${encodeURIComponent(dev.id)}">All activity of ${e(dev.id)} →</a></p></details>`;

  const body = `<style>${PAGE_CSS}${PANELS_CSS}</style>
<p style="margin:0 0 12px"><a href="/">← All devices</a></p>
${flashHtml(d.flash)}${head}
<div class="grid"><div>${screen}${controls}${output}</div><div>${actionsBox}</div></div>
${telemetry}
${history}${manage}
<div id="lightbox" class="lb" hidden><img alt="full size"><div class="cap"></div></div>
<p class="mut">Every request here is queued with Claude's requests and appears in the audit log as <code>dashboard:${e(d.login)}</code>.</p>
<script type="application/json" id="data">${jsonForScript(data)}</script>
<script>${ALERT_JS}
${PANELS_JS}
${SCRIPT}</script>`;
  return layout(`benchlink – ${dev.id}`, body, d.login, d.csrf, "devices");
}
