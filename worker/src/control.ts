// Manual control page for one device: screenshot, actions generated from the manifest, SCPI console.
// Every request goes through the same path as the MCP tools (queue, read-only rules, audit log).

import { escapeHtml as e } from "./auth";
import { layout } from "./dashboard";
import type { Manifest } from "./protocol";

export interface ControlData {
  login: string;
  csrf: string;
  device: { id: string; label: string; online: boolean; last_seen: string | null; read_only: boolean; agent_version: string | null };
  manifest: Manifest | null;
}

const CONTROL_CSS = `
.grid{display:grid;grid-template-columns:minmax(0,1.3fr) minmax(0,1fr);gap:20px}@media (max-width:900px){.grid{grid-template-columns:1fr}}
.shot{width:100%;border:1px solid var(--line);border-radius:6px;background:#000;min-height:120px;display:block}
.act{border-top:1px solid var(--line);padding:10px 0}.act:first-of-type{border-top:0}
.act h3{font-size:14px;margin:0 0 2px}.act p{margin:0 0 6px;color:var(--mut);font-size:12px}
.fields{display:flex;flex-wrap:wrap;gap:8px;align-items:end;margin-bottom:6px}
.fields label{display:flex;flex-direction:column;font-size:12px;color:var(--mut);gap:2px}
select,input[type=number],textarea,input.mono{font:inherit;padding:4px 6px;border:1px solid var(--line);border-radius:6px;background:var(--bg);color:var(--fg)}
.badge{font-size:11px;padding:1px 6px;border-radius:10px;border:1px solid var(--warn);color:var(--warn);margin-left:6px}
#console{height:220px;overflow:auto;background:var(--bg);border:1px solid var(--line);border-radius:6px;padding:8px;margin:0 0 8px;white-space:pre-wrap}
#log .entry{border-top:1px solid var(--line);padding:8px 0}#log pre{white-space:pre-wrap;overflow-wrap:anywhere;margin:4px 0;max-height:320px;overflow:auto}
#log img{max-width:100%;border:1px solid var(--line);border-radius:6px}
svg.plot{width:100%;height:220px;background:var(--bg);border:1px solid var(--line);border-radius:6px}
button:disabled{opacity:.45;cursor:not-allowed}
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
  for (const k of kids) n.append(k instanceof Node ? k : document.createTextNode(String(k)));
  return n;
};

async function call(action, args, timeout_ms) {
  const resp = await fetch("/dashboard/api/call", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-CSRF-Token": D.csrf },
    body: JSON.stringify({ device_id: D.id, action, args, timeout_ms }),
  });
  if (resp.status === 401 || resp.status === 403) return { ok: false, error: "not logged in or session expired: reload the page", content: [], duration_ms: 0 };
  return resp.json();
}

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
    // envelope: band from the maxima (left to right) back along the minima (right to left)
    const loPts = ts.map((t, i) => (isFinite(lo[i]) ? x(t).toFixed(1) + "," + y(lo[i]).toFixed(1) : null)).filter(Boolean);
    add("polygon", { points: pts + " " + loPts.reverse().join(" "), fill: "#2f6fd6", "fill-opacity": 0.25, stroke: "none" });
    add("polyline", { points: loPts.reverse().join(" "), fill: "none", stroke: "#2f6fd6", "stroke-width": 1 });
  }
  add("polyline", { points: pts, fill: "none", stroke: "#2f6fd6", "stroke-width": lo ? 1 : 1.2 });
  const fmt = (n) => Number(n.toPrecision(3));
  add("text", { x: 2, y: P + 4, "font-size": 11, fill: "currentColor" }, fmt(vmax) + " V");
  add("text", { x: 2, y: H - P, "font-size": 11, fill: "currentColor" }, fmt(vmin) + " V");
  add("text", { x: P, y: H - 8, "font-size": 11, fill: "currentColor" }, fmt(tmin) + " s");
  add("text", { x: W - P, y: H - 8, "font-size": 11, fill: "currentColor", "text-anchor": "end" }, fmt(tmax) + " s");
  return svg;
}

function renderContent(res) {
  const box = el("div");
  if (!res.ok) box.append(el("div", { class: "bad" }, "Error: " + (res.error || "unknown error")));
  for (const item of res.content || []) {
    if (item.type === "text") box.append(el("pre", { class: "mono" }, item.text));
    else if (item.type === "image") box.append(el("img", { src: "data:" + item.mime_type + ";base64," + item.data, alt: "image from device" }));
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
  const head = el("div", {}, el("b", {}, action), " ", el("span", { class: "mono mut" }, JSON.stringify(args || {})), " ",
    el("span", { class: res.ok ? "ok" : "bad" }, res.ok ? "ok" : "error"), el("span", { class: "mut" }, " · " + res.duration_ms + " ms · " + new Date().toLocaleTimeString()));
  const entry = el("div", { class: "entry" }, head, renderContent(res));
  const log = $("#log");
  log.querySelector(".placeholder")?.remove();
  log.prepend(entry);
  while (log.children.length > 15) log.lastChild.remove();
}

// -- emergency stop: stay on the page (the form still works without JavaScript) -----------------
$("#estop").addEventListener("submit", async (ev) => {
  ev.preventDefault();
  logResult("emergency_stop", {}, await call("emergency_stop", {}));
});

// -- screenshot --------------------------------------------------------------------------------
let shotBusy = false, shotTimer = null;
async function refreshShot() {
  if (shotBusy) return;
  shotBusy = true; $("#shotState").textContent = "loading…";
  try {
    const res = await call("screenshot", {});
    const img = (res.content || []).find((c) => c.type === "image");
    if (img) { $("#shot").src = "data:" + img.mime_type + ";base64," + img.data; $("#shot").style.display = "block"; $("#shotEmpty")?.remove(); $("#shotState").textContent = new Date().toLocaleTimeString() + " · " + res.duration_ms + " ms"; }
    else { $("#shotState").textContent = "Error: " + (res.error || "no image"); }
  } finally { shotBusy = false; }
}
if ($("#shotBtn")) {
  $("#shotBtn").addEventListener("click", refreshShot);
  $("#shotAuto").value = "0"; // browsers may restore the previous choice on reload; always start off
  $("#shotAuto").addEventListener("change", (ev) => {
    clearInterval(shotTimer); shotTimer = null;
    const s = Number(ev.target.value);
    // Only while the tab is visible: a forgotten background tab must not keep polling the device.
    if (s > 0) shotTimer = setInterval(() => { if (document.visibilityState === "visible") refreshShot(); }, s * 1000);
  });
}

// -- actions -----------------------------------------------------------------------------------
function fieldFor(name, spec, required) {
  const label = el("label", {}, name + (required ? " *" : ""));
  let input;
  if (Array.isArray(spec.enum)) {
    input = el("select", { "data-name": name, "data-type": spec.type || "string" });
    if (!required && spec.default === undefined) input.append(el("option", { value: "" }, "—"));
    for (const v of spec.enum) input.append(el("option", { value: String(v), selected: spec.default === v }, String(v)));
  } else if (spec.type === "boolean") {
    input = el("select", { "data-name": name, "data-type": "boolean" }, el("option", { value: "" }, "—"), el("option", { value: "true", selected: spec.default === true }, "true"), el("option", { value: "false", selected: spec.default === false }, "false"));
  } else if (spec.type === "integer" || spec.type === "number") {
    input = el("input", { type: "number", "data-name": name, "data-type": spec.type, step: spec.type === "integer" ? 1 : "any", min: spec.minimum, max: spec.maximum, value: spec.default, style: "width:9em" });
  } else if (spec.type === "object" || spec.type === "array") {
    input = el("textarea", { "data-name": name, "data-type": "json", rows: 2, cols: 24, placeholder: "JSON" });
  } else {
    input = el("input", { class: "mono", "data-name": name, "data-type": "string", value: spec.default ?? "", style: "width:14em" });
  }
  if (spec.description) label.title = spec.description;
  label.append(input);
  return label;
}

function collect(form) {
  const args = {};
  for (const inp of form.querySelectorAll("[data-name]")) {
    const v = inp.value.trim();
    if (v === "") continue;
    const t = inp.dataset.type;
    args[inp.dataset.name] = t === "integer" ? parseInt(v, 10) : t === "number" ? Number(v) : t === "boolean" ? v === "true" : t === "json" ? JSON.parse(v) : v;
  }
  return args;
}

const list = $("#actions");
for (const a of D.actions) {
  if (a.name === "emergency_stop" || a.name === "screenshot") continue;
  const schema = a.input_schema || {};
  const req = new Set(schema.required || []);
  const fields = el("div", { class: "fields" });
  for (const [name, spec] of Object.entries(schema.properties || {})) fields.append(fieldFor(name, spec, req.has(name)));
  const blocked = a.mutating && D.read_only;
  const btn = el("button", { disabled: blocked || !D.online, title: blocked ? "device is read-only" : "" }, "Run");
  const form = el("form", { class: "act" },
    el("h3", {}, a.name, a.mutating ? el("span", { class: "badge" }, "changes the instrument") : ""),
    el("p", {}, a.description || ""), fields, btn);
  form.addEventListener("submit", async (ev) => {
    ev.preventDefault();
    let args;
    try { args = collect(form); } catch (err) { logResult(a.name, {}, { ok: false, error: "invalid JSON in a field", content: [], duration_ms: 0 }); return; }
    if (a.mutating && !confirm("Run '" + a.name + "'? It changes the instrument.")) return;
    btn.disabled = true; btn.textContent = "Running…";
    try { logResult(a.name, args, await call(a.name, args)); } finally { btn.disabled = blocked || !D.online; btn.textContent = "Run"; }
  });
  list.append(form);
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
      else if (c.type === "image") node.append(el("img", { src: "data:" + c.mime_type + ";base64," + c.data, style: "max-width:100%" }));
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
`;

export function controlPage(d: ControlData): string {
  const m = d.manifest;
  const actions = m?.actions ?? [];
  const hasShot = actions.some((a) => a.name === "screenshot");
  const data = { id: d.device.id, csrf: d.csrf, online: d.device.online, read_only: d.device.read_only, actions };
  const status = d.device.online ? `<span class="ok">online</span>` : `<span class="bad">offline</span>`;
  const body = `<style>${CONTROL_CSS}</style>
<p><a href="/">← all devices</a></p>
<section>
<h2>${e(d.device.id)}${d.device.label ? ` · ${e(d.device.label)}` : ""}</h2>
<p>${status} · ${e(m ? `${m.vendor} ${m.model}` : "never connected")} · ${d.device.read_only ? "<b>read-only</b>: actions that change the instrument are refused" : "read/write"}
${d.device.agent_version ? ` · <span class="mut">${e(d.device.agent_version)}</span>` : ""}
<form id="estop" class="inline" method="post" action="/dashboard/estop"><input type="hidden" name="csrf" value="${e(d.csrf)}"><input type="hidden" name="device_id" value="${e(d.device.id)}">
<button class="stop">EMERGENCY STOP</button></form></p>
${m?.description ? `<p class="mut">${e(m.description)}</p>` : ""}
${d.device.online ? "" : `<p class="bad">The device is offline; actions will fail until its agent reconnects.</p>`}
<p class="mut">Every request here is queued with Claude's requests and appears in the audit log as <code>dashboard:${e(d.login)}</code>.</p>
</section>
<div class="grid"><div>
${
  hasShot
    ? `<section><h2>Screen</h2><div id="shotEmpty" class="shot mut" style="display:flex;align-items:center;justify-content:center;aspect-ratio:16/10">No screenshot yet: press Refresh.</div>
<img id="shot" class="shot" alt="screenshot of the device" style="display:none">
<p><button id="shotBtn" ${d.device.online ? "" : "disabled"}>Refresh</button>
<label class="mut" title="Refreshes only while this tab is visible">auto <select id="shotAuto"><option value="0">off</option><option value="5">5 s</option><option value="10">10 s</option><option value="30">30 s</option></select></label>
<span id="shotState" class="mut"></span></p></section>`
    : ""
}
${
  m?.supports_scpi
    ? `<section><h2>SCPI console</h2><div id="console" class="mono"></div>
<form id="scpiForm"><input id="scpiCmd" class="mono" style="width:70%" placeholder="*IDN?   (↑/↓ history)" autocomplete="off" ${d.device.online ? "" : "disabled"}> <button>Send</button>
<button type="button" data-scpi="*IDN?">*IDN?</button> <button type="button" data-scpi=":SYSTem:ERRor?">:SYST:ERR?</button></form></section>`
    : ""
}
<section><h2>Output</h2><div id="log"><p class="mut placeholder">Results of actions appear here.</p></div></section>
</div><div>
<section><h2>Actions</h2><div id="actions"></div>${actions.length ? "" : `<p class="mut">No manifest yet: the device has never connected.</p>`}</section>
</div></div>
<script type="application/json" id="data">${jsonForScript(data)}</script>
<script>${SCRIPT}</script>`;
  return layout(`benchlink – ${d.device.id}`, body, d.login, d.csrf);
}
