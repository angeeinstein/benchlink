// Server-rendered dashboard pages.

import { escapeHtml as e } from "./auth";
import type { AuditRow, KeyRow } from "./db";
import type { DeviceSummary } from "./devices";
import type { StoredEvent } from "./hub";

const CSS = `
:root{--bg:#f7f7f5;--fg:#1d1d1b;--mut:#6b6b66;--line:#deded8;--ok:#1f7a3a;--bad:#b42318;--warn:#9a6700;--card:#fff;--link:#1f5fbf}
@media (prefers-color-scheme:dark){:root{--bg:#161615;--fg:#ececea;--mut:#9b9b95;--line:#33332f;--ok:#4cc276;--bad:#ff6b5b;--warn:#e3b341;--card:#1f1f1d;--link:#7aaeff}}
a{color:var(--link)}
*{box-sizing:border-box}body{margin:0;font:14px/1.45 system-ui,-apple-system,Segoe UI,sans-serif;background:var(--bg);color:var(--fg)}
header{display:flex;align-items:center;gap:16px;padding:12px 24px;border-bottom:1px solid var(--line);background:var(--card)}
header h1{font-size:16px;margin:0;flex:1}main{padding:20px 24px;max-width:1200px}
section{background:var(--card);border:1px solid var(--line);border-radius:8px;padding:16px;margin-bottom:20px}
h2{font-size:14px;margin:0 0 12px;text-transform:uppercase;letter-spacing:.04em;color:var(--mut)}
table{border-collapse:collapse;width:100%}th,td{text-align:left;padding:6px 8px;border-bottom:1px solid var(--line);vertical-align:top}
th{font-weight:600;color:var(--mut);font-size:12px}td.num{font-variant-numeric:tabular-nums;white-space:nowrap;text-align:right}
.scroll{overflow-x:auto}td.nw{white-space:nowrap}td.wrap{overflow-wrap:anywhere;max-width:420px}
.dot{display:inline-block;width:9px;height:9px;border-radius:50%;margin-right:6px;background:var(--mut)}.on{background:var(--ok)}
.ok{color:var(--ok)}.bad{color:var(--bad)}.oldkey code{color:var(--bad)}.mut{color:var(--mut)}code,.mono{font-family:ui-monospace,SFMono-Regular,Menlo,monospace;font-size:12px}
form.inline{display:inline}button{font:inherit;padding:4px 10px;border:1px solid var(--line);border-radius:6px;background:var(--bg);color:var(--fg);cursor:pointer}
button.stop{background:var(--bad);border-color:var(--bad);color:#fff;font-weight:600}button.stop.big{padding:8px 16px}
input[type=text]{font:inherit;padding:4px 8px;border:1px solid var(--line);border-radius:6px;background:var(--bg);color:var(--fg)}
.notice{border-left:4px solid var(--warn);padding:10px 14px;background:var(--card);margin-bottom:20px;border-radius:4px}
.key{font-family:ui-monospace,monospace;font-size:15px;padding:10px;border:1px dashed var(--warn);border-radius:6px;word-break:break-all;user-select:all}
`;

export function layout(title: string, body: string, login?: string, csrf?: string): string {
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>${e(title)}</title><style>${CSS}</style></head><body>
<header><h1>benchlink</h1>${
    login
      ? `<span class="mut">${e(login)}</span>
<form class="inline" method="post" action="/dashboard/estop"><input type="hidden" name="csrf" value="${e(csrf)}"><input type="hidden" name="device_id" value="all">
<button class="stop big" onclick="return confirm('Emergency stop ALL devices?')">EMERGENCY STOP ALL</button></form>
<form class="inline" method="post" action="/logout"><input type="hidden" name="csrf" value="${e(csrf)}"><button>Log out</button></form>`
      : ""
  }</header><main>${body}</main></body></html>`;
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

function ago(iso: string | null): string {
  if (!iso) return "never";
  const s = Math.round((Date.now() - Date.parse(iso)) / 1000);
  if (s < 60) return `${s} s ago`;
  if (s < 3600) return `${Math.round(s / 60)} min ago`;
  if (s < 86400) return `${Math.round(s / 3600)} h ago`;
  return iso.slice(0, 16).replace("T", " ");
}

export interface DashboardData {
  login: string;
  csrf: string;
  devices: DeviceSummary[];
  keys: KeyRow[];
  audit: AuditRow[];
  events: Record<string, StoredEvent[]>;
  flash?: { kind: "key"; device_id: string; key: string } | { kind: "info" | "error"; text: string };
}

export function dashboardPage(d: DashboardData): string {
  const csrf = `<input type="hidden" name="csrf" value="${e(d.csrf)}">`;
  let flash = "";
  if (d.flash?.kind === "key") {
    flash = `<div class="notice"><p><b>New key for <code>${e(d.flash.device_id)}</code>.</b> Copy it now: it is shown only once and cannot be recovered.</p>
<div class="key">${e(d.flash.key)}</div>
<p class="mut">Put it into <code>agent.toml</code> (<code>key = "…"</code>, or better <code>key_env</code>/<code>key_file</code>).</p></div>`;
  } else if (d.flash) {
    flash = `<div class="notice"><p class="${d.flash.kind === "error" ? "bad" : ""}">${e(d.flash.text)}</p></div>`;
  }

  const deviceRows = d.devices
    .map((dev) => {
      // Newest first (listKeys orders by created_at DESC). Several active keys are allowed so a key
      // can be replaced without downtime; the older ones are highlighted as a reminder to revoke.
      const keys = d.keys.filter((k) => k.device_id === dev.id && !k.revoked_at);
      const keyCells = keys.length
        ? keys
            .map(
              (k, i) => `<div${i > 0 ? ` class="oldkey" title="An older key: revoke it once the agent uses the newest key."` : ""}><code>${e(k.key_prefix)}…</code>${
                i > 0 ? ` <span class="bad">older key</span>` : ""
              } <span class="mut">used ${e(ago(k.last_used_at))}</span>
<form class="inline" method="post" action="/dashboard/keys/revoke">${csrf}<input type="hidden" name="key_id" value="${e(k.id)}">
<button onclick="return confirm('Revoke this key? The device is disconnected immediately.')">Revoke</button></form></div>`,
            )
            .join("")
        : `<span class="mut">no active key</span>`;
      return `<tr>
<td><span class="dot ${dev.online ? "on" : ""}"></span><a href="/devices/${encodeURIComponent(dev.id)}"><b>${e(dev.id)}</b></a>${dev.label ? `<div class="mut">${e(dev.label)}</div>` : ""}</td>
<td>${e([dev.vendor, dev.model].filter(Boolean).join(" ") || "–")}<div class="mut">${e(dev.kind || "")}</div></td>
<td>${dev.online ? `<span class="ok">online</span>` : `<span class="mut">offline</span>`}<div class="mut">seen ${e(ago(dev.last_seen))}</div>${dev.busy ? `<div class="mut">busy, ${dev.queue_length} queued</div>` : ""}</td>
<td><form class="inline" method="post" action="/dashboard/devices/readonly">${csrf}<input type="hidden" name="device_id" value="${e(dev.id)}"><input type="hidden" name="read_only" value="${dev.read_only ? "0" : "1"}">
${dev.read_only ? `<b>read-only</b>` : "read/write"}<br><button>${dev.read_only ? "Allow writes" : "Make read-only"}</button></form></td>
<td>${keyCells}<form class="inline" method="post" action="/dashboard/keys/new">${csrf}<input type="hidden" name="device_id" value="${e(dev.id)}"><button>New key</button></form></td>
<td class="nw"><form class="inline" method="post" action="/dashboard/estop">${csrf}<input type="hidden" name="device_id" value="${e(dev.id)}"><button class="stop">STOP</button></form>
<form class="inline" method="post" action="/dashboard/devices/delete">${csrf}<input type="hidden" name="device_id" value="${e(dev.id)}">
<button onclick="return confirm('Delete device ${e(dev.id)} and all its keys?')">Delete</button></form></td></tr>`;
    })
    .join("");

  const auditRows = d.audit
    .map(
      (a) => `<tr><td class="mono nw">${e(a.ts.slice(5, 19).replace("T", " "))}</td><td>${e(a.caller)}</td><td>${e(a.device_id)}</td>
<td class="nw">${a.tool !== a.action ? `${e(a.tool)} / ` : ""}<b>${e(a.action)}</b></td><td class="mono wrap">${e(a.args.slice(0, 120))}</td>
<td class="wrap ${a.ok ? "ok" : "bad"}">${a.ok ? "ok" : e((a.error ?? "error").slice(0, 200))}</td><td class="num">${a.duration_ms} ms</td></tr>`,
    )
    .join("");

  const eventRows = Object.entries(d.events)
    .flatMap(([id, evs]) => evs.map((ev) => ({ id, ...ev })))
    .sort((a, b) => b.ts.localeCompare(a.ts))
    .slice(0, 30)
    .map((ev) => `<tr><td class="mono">${e(ev.ts.slice(0, 19).replace("T", " "))}</td><td>${e(ev.id)}</td><td>${e(ev.name)}</td><td class="mono">${e(JSON.stringify(ev.data).slice(0, 200))}</td></tr>`)
    .join("");

  const body = `${flash}
<section><h2>Devices</h2>
<div class="scroll"><table><tr><th>Device</th><th>Model</th><th>State</th><th>Mode</th><th>Keys</th><th></th></tr>${deviceRows || `<tr><td colspan="6" class="mut">No devices yet.</td></tr>`}</table></div>
<form method="post" action="/dashboard/devices/new" style="margin-top:14px">${csrf}
<input type="text" name="device_id" placeholder="device id, e.g. mho934" pattern="[a-z0-9][a-z0-9_\\-]{0,63}" required>
<input type="text" name="label" placeholder="label (optional)"> <button>Add device and create key</button></form></section>
<section><h2>Recent requests</h2><div class="scroll"><table><tr><th>Time (UTC)</th><th>Caller</th><th>Device</th><th>Tool / action</th><th>Args</th><th>Result</th><th>Duration</th></tr>
${auditRows || `<tr><td colspan="7" class="mut">Nothing yet.</td></tr>`}</table></div></section>
${eventRows ? `<section><h2>Device events</h2><table><tr><th>Time (UTC)</th><th>Device</th><th>Event</th><th>Data</th></tr>${eventRows}</table></section>` : ""}
<p class="mut">Click a device to control it by hand. MCP endpoint: <code>/mcp</code>. Page reloads every 15 s. <a href="/">Reload</a></p>
<script>setTimeout(()=>{if(!document.querySelector('.key')&&!document.activeElement.matches('input'))location.href='/'},15000)</script>`;
  return layout("benchlink", body, d.login, d.csrf);
}

const CONSENT_CSS = CSS;

export function consentPage(opts: { clientName: string; redirectHost: string; handle: string; login?: string }): string {
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>benchlink – authorize</title><style>${CONSENT_CSS}</style></head><body><header><h1>benchlink</h1></header><main><section>
<h2>Authorize access</h2>
<p><b>${e(opts.clientName)}</b> wants to use your benchlink lab instruments.</p>
<p class="mut">After approval you sign in with GitHub. Only allowed GitHub accounts get access. You will be sent back to <code>${e(opts.redirectHost)}</code>.</p>
<form method="post" action="/authorize"><input type="hidden" name="handle" value="${e(opts.handle)}">
<button name="decision" value="approve">Approve</button> <button name="decision" value="deny">Deny</button></form>
</section></main></body></html>`;
}
