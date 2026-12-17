// Server-rendered dashboard pages: layout, home (device cards), activity (audit log), login.

import { escapeHtml as e } from "./auth";
import type { AuditRow } from "./db";
import type { DeviceSummary } from "./devices";

export const CSS = `
:root{--bg:#f6f6f3;--fg:#1d1d1b;--mut:#6b6b66;--line:#deded8;--ok:#1f7a3a;--bad:#b42318;--warn:#9a6700;--card:#fff;--link:#1f5fbf;--accent:#2f6fd6;--accent-fg:#fff;--stop:#b42318}
@media (prefers-color-scheme:dark){:root{--bg:#141413;--fg:#ececea;--mut:#9b9b95;--line:#33332f;--ok:#4cc276;--bad:#ff6b5b;--warn:#e3b341;--card:#1e1e1c;--link:#7aaeff;--accent:#6ea8ff;--accent-fg:#0b1a33;--stop:#d0342c}}
a{color:var(--link)}*{box-sizing:border-box}
body{margin:0;font:14px/1.45 system-ui,-apple-system,Segoe UI,sans-serif;background:var(--bg);color:var(--fg)}
header{display:flex;align-items:center;gap:14px;padding:10px 24px;border-bottom:1px solid var(--line);background:var(--card);flex-wrap:wrap}
header h1{font-size:16px;margin:0}header nav{display:flex;gap:4px;flex:1}
header h1 a.brand{display:flex;align-items:center;gap:8px;color:var(--fg);text-decoration:none}
header nav a{padding:6px 10px;border-radius:6px;color:var(--fg);text-decoration:none}header nav a.cur{background:var(--bg);font-weight:600}
main{padding:20px 24px;max-width:1280px}
section{background:var(--card);border:1px solid var(--line);border-radius:10px;padding:16px;margin-bottom:20px}
h2{font-size:13px;margin:0 0 12px;text-transform:uppercase;letter-spacing:.05em;color:var(--mut)}
table{border-collapse:collapse;width:100%}th,td{text-align:left;padding:6px 8px;border-bottom:1px solid var(--line);vertical-align:top}
th{font-weight:600;color:var(--mut);font-size:12px}td.num{font-variant-numeric:tabular-nums;white-space:nowrap;text-align:right}
.scroll{overflow-x:auto}td.nw{white-space:nowrap}td.wrap{overflow-wrap:anywhere;max-width:420px}
.dot{display:inline-block;width:9px;height:9px;border-radius:50%;margin-right:6px;background:var(--mut);flex:none}.dot.on{background:var(--ok)}
.ok{color:var(--ok)}.bad{color:var(--bad)}.warn{color:var(--warn)}.mut{color:var(--mut)}
code,.mono{font-family:ui-monospace,SFMono-Regular,Menlo,monospace;font-size:12px}
form.inline{display:inline}
button,.btn{font:inherit;padding:5px 12px;border:1px solid var(--line);border-radius:6px;background:var(--bg);color:var(--fg);cursor:pointer;text-decoration:none;display:inline-block}
button:disabled{opacity:.45;cursor:not-allowed}
button.stop{background:var(--stop);border-color:var(--stop);color:#fff;font-weight:600}button.stop.big{padding:7px 14px}
button.primary,.btn.primary{background:var(--accent);border-color:var(--accent);color:var(--accent-fg)}
input[type=text],input[type=number],select,textarea{font:inherit;padding:5px 8px;border:1px solid var(--line);border-radius:6px;background:var(--bg);color:var(--fg)}
.notice{border-left:4px solid var(--warn);padding:10px 14px;background:var(--card);margin-bottom:20px;border-radius:6px}
.notice.err{border-left-color:var(--bad)}
.agentcfg{display:flex;flex-wrap:wrap;gap:8px 12px;align-items:center;margin:10px 0 4px}
.key{font-family:ui-monospace,monospace;font-size:15px;padding:10px;border:1px dashed var(--warn);border-radius:6px;word-break:break-all;user-select:all}
.badge{display:inline-block;font-size:11px;padding:1px 7px;border-radius:10px;border:1px solid var(--line);color:var(--mut);white-space:nowrap}
.badge.warn{border-color:var(--warn);color:var(--warn)}.badge.bad{border-color:var(--bad);color:var(--bad)}
.cards{display:grid;grid-template-columns:repeat(auto-fill,minmax(300px,1fr));gap:16px;margin-bottom:20px}
.card{background:var(--card);border:1px solid var(--line);border-radius:10px;padding:14px;display:flex;flex-direction:column;gap:8px}
.card .title{display:flex;align-items:center;gap:6px;font-size:15px}.card .title a{color:var(--fg);text-decoration:none;font-weight:600}
.card .meta{color:var(--mut);font-size:13px}.card .actions{display:flex;gap:8px;margin-top:auto;align-items:center}
.thumb{width:100%;aspect-ratio:16/10;object-fit:contain;background:#000;border-radius:6px;border:1px solid var(--line);display:block}
.card.add{border-style:dashed;justify-content:center}.card.add input{width:100%}
.tele{display:flex;flex-wrap:wrap;gap:6px 16px}.tele .rd{display:flex;flex-direction:column}.tele .rd b{font-size:20px;font-variant-numeric:tabular-nums}.tele .rd span{font-size:11px;color:var(--mut)}
.lv-warning{color:var(--warn)}.lv-alarm{color:var(--bad);font-weight:600}
.alert{border-radius:6px;padding:4px 8px;font-size:13px;border:1px solid var(--warn);color:var(--warn)}.alert.alarm{border-color:var(--bad);color:var(--bad);font-weight:600}
details>summary{cursor:pointer}details.box{border:1px solid var(--line);border-radius:8px;padding:8px 12px;margin:8px 0}
details.box>summary{font-weight:600}
.filters{display:flex;gap:8px;flex-wrap:wrap;align-items:center;margin-bottom:12px}
`;

export type Page = "devices" | "benches" | "activity" | "";

export function layout(title: string, body: string, login?: string, csrf?: string, page: Page = ""): string {
  const nav = login
    ? `<nav><a href="/" class="${page === "devices" ? "cur" : ""}">Devices</a><a href="/benches" class="${page === "benches" ? "cur" : ""}">Benches</a><a href="/activity" class="${page === "activity" ? "cur" : ""}">Activity</a><a href="/app/devices" title="The new dashboard app, made for phones (preview)">New app</a></nav>
<span class="mut">${e(login)}</span>
<form class="inline" method="post" action="/dashboard/estop"><input type="hidden" name="csrf" value="${e(csrf)}"><input type="hidden" name="device_id" value="all">
<button class="stop big" onclick="return confirm('Emergency stop ALL devices?')">EMERGENCY STOP ALL</button></form>
<form class="inline" method="post" action="/logout"><input type="hidden" name="csrf" value="${e(csrf)}"><button>Log out</button></form>`
    : `<nav></nav>`;
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>${e(title)}</title><link rel="icon" href="/app/icon.svg" type="image/svg+xml"><link rel="apple-touch-icon" href="/app/apple-touch-icon.png"><style>${CSS}</style></head><body>
<header><h1><a class="brand" href="/"><img src="/app/icon.svg" alt="" width="26" height="26">benchlink</a></h1>${nav}</header><main>${body}</main></body></html>`;
}

export function loginPage(message?: string): string {
  return layout(
    "benchlink – login",
    `<section>${message ? `<p class="bad">${e(message)}</p>` : ""}<p>Sign in with an allowed GitHub account to manage devices.</p>
<p><a href="/login"><button>Sign in with GitHub</button></a></p></section>`,
  );
}

export function messagePage(title: string, message: string, status = "error"): string {
  return layout(title, `<section><p class="${status === "error" ? "bad" : "ok"}">${e(message)}</p><p><a href="/">Back</a></p></section>`);
}

export function ago(iso: string | null): string {
  if (!iso) return "never";
  const s = Math.round((Date.now() - Date.parse(iso)) / 1000);
  if (s < 60) return `${s} s ago`;
  if (s < 3600) return `${Math.round(s / 60)} min ago`;
  if (s < 86400) return `${Math.round(s / 3600)} h ago`;
  return iso.slice(0, 16).replace("T", " ");
}

export type Flash =
  | { kind: "key"; device_id: string; key: string; label?: string; hub_url?: string }
  | { kind: "info" | "error"; text: string };

// Builds the agent config file for a new key in the browser (nothing is sent anywhere): a
// complete agent.toml with the hub URL and one device, for "Import device file…" in the agent
// window. The device type decides the driver lines.
const AGENT_CFG_SCRIPT = String.raw`
(() => {
  const q = (s) => '"' + String(s).replace(/\\/g, "\\\\").replace(/"/g, '\\"').replace(/\n/g, "\\n").replace(/\r/g, "\\r").replace(/\t/g, "\\t") + '"';
  for (const box of document.querySelectorAll("[data-agentcfg]")) {
    const d = JSON.parse(box.dataset.agentcfg);
    const sel = box.querySelector("select"), a = box.querySelector("a");
    sel.value = /cam/.test(d.id) ? "camera" : /psu|supply/.test(d.id) ? "sim_psu" : /sim/.test(d.id) ? "rigol_sim" : "rigol_mho";
    const build = () => {
      const t = sel.value;
      const L = [
        "# benchlink agent config for device " + q(d.id) + ", downloaded " + new Date().toISOString().slice(0, 10),
        "# Import it in the benchlink agent window (Import device file...), or use it as agent.toml.",
        "# It contains the device key: keep it private and delete it after importing.",
        "",
        "[hub]",
        "url = " + q(d.hub),
        "",
        "[[device]]",
        "id = " + q(d.id),
        "driver = " + q(t === "rigol_sim" ? "rigol_mho" : t),
        "key = " + q(d.key),
      ];
      if (d.label) L.push("description = " + q(d.label));
      if (t === "rigol_mho" || t === "scpi_raw") L.push('host = ""            # the instrument IP address: fill in here or in the agent window', "port = 5555");
      if (t === "rigol_sim") L.push("simulate = true      # built-in simulated scope, no instrument needed");
      if (t === "sim_psu") L.push("", "[device.options]", "v_limit = 25", "i_limit = 5");
      if (t === "camera") L.push("", "[device.options]", 'backend = "auto"      # webcam via ffmpeg, Raspberry Pi camera via rpicam, or "sim"', 'device = ""           # which camera: see  benchlink-agent cameras', "width = 1280", "height = 720");
      a.href = "data:application/toml;charset=utf-8," + encodeURIComponent(L.join("\n") + "\n");
    };
    sel.addEventListener("change", build);
    build();
  }
})();
`;

export function flashHtml(flash?: Flash): string {
  if (!flash) return "";
  if (flash.kind === "key") {
    return `<div class="notice"><p><b>New key for <code>${e(flash.device_id)}</code>.</b> Copy it now: it is shown only once and cannot be recovered.</p>
<div class="key">${e(flash.key)}</div>
${
      flash.hub_url
        ? `<div class="agentcfg" data-agentcfg="${e(JSON.stringify({ id: flash.device_id, key: flash.key, label: flash.label ?? "", hub: flash.hub_url }))}">
<label>Device type <select>
<option value="rigol_mho">Rigol MHO900 oscilloscope</option>
<option value="rigol_sim">Simulated Rigol scope (built into the agent)</option>
<option value="scpi_raw">Other SCPI instrument</option>
<option value="sim_psu">Simulated power supply</option>
<option value="camera">Camera (webcam, Raspberry Pi camera)</option>
</select></label>
<a class="btn primary" download="benchlink-${e(flash.device_id)}.toml" href="#">Download agent config</a>
<span class="mut">Then use <b>Import device file…</b> in the benchlink agent window. The file contains the key: delete it after importing.</span>
</div><script>${AGENT_CFG_SCRIPT}</script>`
        : ""
    }
<p class="mut">Or put it into <code>agent.toml</code> yourself (<code>key = "…"</code>, <code>key_env</code> or <code>key_file</code>). Revoke the older key once the agent uses this one.</p></div>`;
  }
  return `<div class="notice${flash.kind === "error" ? " err" : ""}"><p class="${flash.kind === "error" ? "bad" : ""}">${e(flash.text)}</p></div>`;
}

/** Number for display: about 4 significant digits, no exponent for everyday magnitudes. */
export function fmtNum(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v)) return "–";
  const a = Math.abs(v);
  if (a !== 0 && (a < 1e-3 || a >= 1e6)) return v.toExponential(3);
  return String(Number(v.toPrecision(4)));
}

type TeleChannel = { name: string; unit?: string; label?: string };

/** Big readouts of the newest telemetry values (declared channels first, at most `max`). */
export function readoutsHtml(latest: { t: string; values: Record<string, number | null> } | null, channels: TeleChannel[], max = 6): string {
  if (!latest) return "";
  const known = new Map(channels.map((c) => [c.name, c]));
  const names = [...channels.map((c) => c.name).filter((n) => n in latest.values), ...Object.keys(latest.values).filter((n) => !known.has(n))].slice(0, max);
  return names
    .map((n) => {
      const c = known.get(n);
      return `<div class="rd" data-ch="${e(n)}"><b>${e(fmtNum(latest.values[n]))}${c?.unit ? ` <small>${e(c.unit)}</small>` : ""}</b><span>${e(c?.label || n)}</span></div>`;
    })
    .join("");
}

export function alertHtml(ev: { ts: string; name: string; level?: string; data?: unknown } | null, maxAgeMs = 24 * 3600_000): string {
  if (!ev || Date.now() - Date.parse(ev.ts) > maxAgeMs) return "";
  const detail = ev.data && typeof ev.data === "object" && "message" in (ev.data as object) ? String((ev.data as { message: unknown }).message) : "";
  return `<div class="alert ${ev.level === "alarm" ? "alarm" : ""}" title="${e(JSON.stringify(ev.data ?? null).slice(0, 300))}">${ev.level === "alarm" ? "⚠ alarm" : "warning"} ${e(ago(ev.ts))}: ${e(ev.name)}${detail ? ` – ${e(detail.slice(0, 120))}` : ""}</div>`;
}

export function thumbUrl(deviceId: string, historyId: number): string {
  return `/dashboard/history/${encodeURIComponent(deviceId)}/${historyId}/image`;
}

// -- home: device cards ---------------------------------------------------------------------

export interface HomeDevice extends DeviceSummary {
  active_keys: number;
}

export interface HomeData {
  login: string;
  csrf: string;
  devices: HomeDevice[];
  flash?: Flash;
}

function deviceCard(dev: HomeDevice, csrf: string): string {
  const keyBadge =
    dev.active_keys === 0
      ? `<span class="badge bad" title="The device cannot connect without a key">no key</span>`
      : dev.active_keys > 1
        ? `<span class="badge warn" title="Several active keys: revoke the older ones on the device page">${dev.active_keys} keys</span>`
        : "";
  const thumb = dev.last_image_id
    ? `<a href="/devices/${encodeURIComponent(dev.id)}"><img class="thumb" data-thumb src="${thumbUrl(dev.id, dev.last_image_id)}" alt="last screenshot of ${e(dev.id)}" loading="lazy"></a>`
    : "";
  return `<div class="card" data-device="${e(dev.id)}">
<div class="title"><span class="dot ${dev.online ? "on" : ""}" data-dot></span><a href="/devices/${encodeURIComponent(dev.id)}">${e(dev.id)}</a>
${dev.read_only ? `<span class="badge">read-only</span>` : ""}${keyBadge}</div>
${dev.label ? `<div>${e(dev.label)}</div>` : ""}
<div class="meta">${e([dev.vendor, dev.model].filter(Boolean).join(" ") || "never connected")}${dev.kind ? ` · ${e(dev.kind)}` : ""}</div>
<div class="meta" data-state>${dev.online ? `<span class="ok">online</span>` : `<span>offline</span>`} · seen ${e(ago(dev.last_seen))}${dev.busy ? ` · busy, ${dev.queue_length} queued` : ""}</div>
<div data-alert>${alertHtml(dev.last_alert)}</div>
<div class="tele" data-tele>${readoutsHtml(dev.telemetry_latest, dev.telemetry_channels, 4)}</div>
${thumb}
<div class="actions"><a class="btn primary" href="/devices/${encodeURIComponent(dev.id)}">Open</a>
<form class="inline" method="post" action="/dashboard/estop"><input type="hidden" name="csrf" value="${e(csrf)}"><input type="hidden" name="device_id" value="${e(dev.id)}"><button class="stop">STOP</button></form></div>
</div>`;
}

/** Client-side helpers shared by the home and device pages: ago() and renderAlert(box, event). */
export const ALERT_JS = String.raw`
const ago = (iso) => { if (!iso) return "never"; const s = Math.round((Date.now() - Date.parse(iso)) / 1000);
  return s < 60 ? s + " s ago" : s < 3600 ? Math.round(s / 60) + " min ago" : s < 86400 ? Math.round(s / 3600) + " h ago" : iso.slice(0, 16).replace("T", " "); };
// Same as alertHtml() on the server, built with text nodes (event data comes from the device).
function renderAlert(box, ev) {
  box.textContent = "";
  if (!ev || Date.now() - Date.parse(ev.ts) > 24 * 3600 * 1000) return;
  const msg = ev.data && typeof ev.data === "object" && "message" in ev.data ? " – " + String(ev.data.message).slice(0, 120) : "";
  const div = document.createElement("div");
  div.className = "alert" + (ev.level === "alarm" ? " alarm" : "");
  div.title = JSON.stringify(ev.data ?? null).slice(0, 300);
  div.textContent = (ev.level === "alarm" ? "⚠ alarm" : "warning") + " " + ago(ev.ts) + ": " + ev.name + msg;
  box.append(div);
}
`;

const HOME_SCRIPT = String.raw`
const fmtNum = (v) => { if (v == null || !isFinite(v)) return "–"; const a = Math.abs(v); return a !== 0 && (a < 1e-3 || a >= 1e6) ? v.toExponential(3) : String(Number(v.toPrecision(4))); };
// Keep the cards current without reloading the page (paused while the tab is hidden).
${ALERT_JS}
async function refresh() {
  if (document.visibilityState !== "visible") return;
  let devs; try { const r = await fetch("/dashboard/api/devices"); if (!r.ok) return; devs = await r.json(); } catch { return; }
  for (const d of devs) {
    const card = document.querySelector('[data-device="' + CSS.escape(d.id) + '"]'); if (!card) continue;
    card.querySelector("[data-dot]").classList.toggle("on", d.online);
    card.querySelector("[data-state]").innerHTML = (d.online ? '<span class="ok">online</span>' : "<span>offline</span>") + " · seen " + ago(d.last_seen) + (d.busy ? " · busy, " + d.queue_length + " queued" : "");
    renderAlert(card.querySelector("[data-alert]"), d.last_alert);
    const tele = card.querySelector("[data-tele]");
    if (d.telemetry_latest) {
      const chans = Object.fromEntries((d.telemetry_channels || []).map((c) => [c.name, c]));
      // declared channels first, as on the server
      const names = [...(d.telemetry_channels || []).map((c) => c.name).filter((n) => n in d.telemetry_latest.values), ...Object.keys(d.telemetry_latest.values).filter((n) => !(n in chans))];
      for (const k of names) {
        let rd = tele.querySelector('[data-ch="' + CSS.escape(k) + '"]');
        if (!rd) {
          // the first sample arrived after the page was rendered: create the readout (max 4 per card)
          if (tele.children.length >= 4) continue;
          const c = chans[k] || {};
          rd = document.createElement("div"); rd.className = "rd"; rd.setAttribute("data-ch", k);
          const b = document.createElement("b"); b.append(document.createTextNode(""));
          if (c.unit) { const sm = document.createElement("small"); sm.textContent = c.unit; b.append(sm); }
          const sp = document.createElement("span"); sp.textContent = c.label || k;
          rd.append(b, sp); tele.append(rd);
        }
        const b = rd.querySelector("b");
        b.firstChild.textContent = fmtNum(d.telemetry_latest.values[k]) + (b.children.length ? " " : "");
      }
    }
    if (!d.last_image_id) continue;
    let img = card.querySelector("[data-thumb]");
    if (!img) {
      const a = document.createElement("a"); a.href = "/devices/" + encodeURIComponent(d.id);
      img = document.createElement("img"); img.className = "thumb"; img.setAttribute("data-thumb", ""); img.alt = "last screenshot of " + d.id;
      a.append(img); card.querySelector(".actions").before(a);
    }
    const u = "/dashboard/history/" + encodeURIComponent(d.id) + "/" + d.last_image_id + "/image";
    if (!img.src.endsWith(u)) img.src = u;
  }
}
setInterval(refresh, 5000);
`;

export function homePage(d: HomeData): string {
  const cards = d.devices.map((dev) => deviceCard(dev, d.csrf)).join("");
  const add = `<div class="card add"><b>Add a device</b>
<form method="post" action="/dashboard/devices/new" style="display:flex;flex-direction:column;gap:8px"><input type="hidden" name="csrf" value="${e(d.csrf)}">
<input type="text" name="device_id" placeholder="device id, e.g. mho934" pattern="[a-z0-9][a-z0-9_\\-]{0,63}" required>
<input type="text" name="label" placeholder="label (optional)">
<button class="primary">Add device and create key</button></form>
<span class="mut" style="font-size:12px">The key is shown once. The device connects with it (see docs/SETUP.md).</span></div>`;
  const body = `${flashHtml(d.flash)}
<div class="cards">${cards}${add}</div>
<p class="mut">Open a device to control it, see its measurement history and manage its keys. Requests and events: <a href="/activity">Activity</a>. MCP endpoint: <code>/mcp</code>.</p>
<script>${HOME_SCRIPT}</script>`;
  return layout("benchlink", body, d.login, d.csrf, "devices");
}

// -- activity: audit log and events ---------------------------------------------------------

export interface ActivityFilters {
  device: string;
  caller: string;
  errors: boolean;
  limit: number;
}

export interface ActivityData {
  login: string;
  csrf: string;
  deviceIds: string[];
  audit: AuditRow[];
  events: { device_id: string; ts: string; name: string; data: unknown; level?: string }[];
  filters: ActivityFilters;
}

export function activityPage(d: ActivityData): string {
  const f = d.filters;
  const opts = [`<option value="">all devices</option>`]
    .concat(d.deviceIds.map((id) => `<option value="${e(id)}"${id === f.device ? " selected" : ""}>${e(id)}</option>`))
    .join("");
  const rows = d.audit
    .map(
      (a) => `<tr><td class="mono nw">${e(a.ts.slice(5, 19).replace("T", " "))}</td><td>${e(a.caller)}</td><td class="nw"><a href="/devices/${encodeURIComponent(a.device_id)}">${e(a.device_id)}</a></td>
<td class="nw">${a.tool !== a.action ? `${e(a.tool)} / ` : ""}<b>${e(a.action)}</b></td><td class="mono wrap">${e(a.args.slice(0, 160))}</td>
<td class="wrap ${a.ok ? "ok" : "bad"}">${a.ok ? "ok" : e((a.error ?? "error").slice(0, 240))}</td><td class="num">${a.duration_ms} ms</td></tr>`,
    )
    .join("");
  const evRows = d.events
    .map((ev) => `<tr><td class="mono nw">${e(ev.ts.slice(5, 19).replace("T", " "))}</td><td>${e(ev.device_id)}</td><td class="lv-${e(ev.level ?? "info")}">${e(ev.level ?? "info")}</td><td>${e(ev.name)}</td><td class="mono wrap">${e(JSON.stringify(ev.data).slice(0, 240))}</td></tr>`)
    .join("");
  const body = `<section><h2>Requests (audit log)</h2>
<form class="filters" method="get" action="/activity">
<select name="device">${opts}</select>
<input type="text" name="caller" placeholder="caller contains…" value="${e(f.caller)}">
<label><input type="checkbox" name="errors" value="1"${f.errors ? " checked" : ""}> errors only</label>
<select name="limit">${[50, 100, 200, 500].map((n) => `<option${n === f.limit ? " selected" : ""}>${n}</option>`).join("")}</select>
<button>Filter</button> <a href="/activity">reset</a></form>
<div class="scroll"><table><tr><th>Time (UTC)</th><th>Caller</th><th>Device</th><th>Tool / action</th><th>Args</th><th>Result</th><th>Duration</th></tr>
${rows || `<tr><td colspan="7" class="mut">No matching requests.</td></tr>`}</table></div></section>
<section><h2>Device events</h2><div class="scroll"><table><tr><th>Time (UTC)</th><th>Device</th><th>Level</th><th>Event</th><th>Data</th></tr>
${evRows || `<tr><td colspan="5" class="mut">No events.</td></tr>`}</table></div></section>`;
  return layout("benchlink – activity", body, d.login, d.csrf, "activity");
}

// -- OAuth consent (MCP clients) ------------------------------------------------------------

export function consentPage(opts: { clientName: string; redirectHost: string; handle: string; login?: string }): string {
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>benchlink – authorize</title><style>${CSS}</style></head><body><header><h1>benchlink</h1></header><main><section>
<h2>Authorize access</h2>
<p><b>${e(opts.clientName)}</b> wants to use your benchlink lab instruments.</p>
<p class="mut">After approval you sign in. Only allowed accounts get access. You will be sent back to <code>${e(opts.redirectHost)}</code>.</p>
<form method="post" action="/authorize"><input type="hidden" name="handle" value="${e(opts.handle)}">
<button name="decision" value="approve" class="primary">Approve</button> <button name="decision" value="deny">Deny</button></form>
</section></main></body></html>`;
}
