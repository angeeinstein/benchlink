// Benches: pages you arrange yourself from panels of several devices, like a lab bench (camera in
// the middle, the power supply's controls on one side, the scope's on the other). A bench is a
// named grid of tiles; each tile shows one panel (worker/src/panels.ts) of one device. Benches are
// shared by everyone who may use the dashboard, like the devices. Every control on a bench goes
// through /dashboard/api/call: the same queue, access levels, read-only mode and audit log.

import { escapeHtml as e } from "./auth";
import { flashHtml, layout, type Flash } from "./dashboard";
import { base64url } from "./db";
import { PANELS_CSS, PANELS_JS } from "./panels";
import { DEVICE_ID_RE, type ActionSpec, type TelemetryChannel } from "./protocol";

export const GRID_COLUMNS = 12;
export const MAX_TILES = 64;
export const MAX_TILE_ROWS = 80;
// Room for every tile stacked at full height: whatever the page's layout rules produce fits.
export const MAX_ROWS = MAX_TILES * MAX_TILE_ROWS + 1;
export const MAX_NAME = 80;
export const MAX_FRAMES = 32;
const MAX_OPTS = 8;
export const BENCH_ID_RE = /^[A-Za-z0-9_-]{8,24}$/;

export interface Tile {
  id: string; // tile id, unique within the bench
  device: string;
  type: string; // panel type, e.g. "power_output"
  key: string; // which panel of that type, e.g. the action name
  x: number; // first column, 1..12
  y: number; // first row, 1..
  w: number; // columns
  h: number; // rows (24 px each, plus the gap)
  opts?: Record<string, string | number | boolean>; // per-tile choices, e.g. { style: "knob" }
}
/** A labelled rectangle drawn around tiles that belong together; moving it moves them. */
export interface Frame {
  id: string;
  label: string;
  x: number;
  y: number;
  w: number;
  h: number;
}
export interface BenchLayout {
  tiles: Tile[];
  frames: Frame[];
}
export interface BenchRow {
  id: string;
  name: string;
  layout: string;
  created_at: string;
  created_by: string;
  updated_at: string;
  updated_by: string;
}

const TILE_ID_RE = /^[A-Za-z0-9_-]{1,24}$/;
const TYPE_RE = /^[a-z][a-z0-9_]{0,31}$/;
const isInt = (v: unknown, lo: number, hi: number): v is number => typeof v === "number" && Number.isInteger(v) && v >= lo && v <= hi;
const OPT_KEY_RE = /^[a-z][a-z0-9_]{0,23}$/;
const CTRL_RE = /[\u0000-\u001f\u007f]/;

function validateOpts(raw: unknown): Record<string, string | number | boolean> | string | undefined {
  if (raw === undefined) return undefined;
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return "opts must be an object";
  const entries = Object.entries(raw as Record<string, unknown>);
  if (entries.length > MAX_OPTS) return `at most ${MAX_OPTS} options`;
  const out: Record<string, string | number | boolean> = {};
  for (const [k, v] of entries) {
    if (!OPT_KEY_RE.test(k)) return `invalid option name`;
    if (typeof v === "string" && v.length <= 40 && !CTRL_RE.test(v)) out[k] = v;
    else if (typeof v === "boolean" || (typeof v === "number" && Number.isFinite(v))) out[k] = v;
    else return `invalid value for option ${k}`;
  }
  return out;
}

/** Checks a layout sent by the dashboard. Returns the clean layout or an error text. */
export function validateLayout(raw: unknown): BenchLayout | string {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return "layout must be an object";
  const tiles = (raw as { tiles?: unknown }).tiles;
  if (!Array.isArray(tiles)) return "layout.tiles must be a list";
  if (tiles.length > MAX_TILES) return `at most ${MAX_TILES} panels per bench`;
  const out: Tile[] = [];
  const ids = new Set<string>();
  for (const [i, t] of tiles.entries()) {
    if (!t || typeof t !== "object") return `tile ${i}: must be an object`;
    const { id, device, type, key, x, y, w, h } = t as Record<string, unknown>;
    if (typeof id !== "string" || !TILE_ID_RE.test(id)) return `tile ${i}: invalid id`;
    if (ids.has(id)) return `tile ${i}: duplicate id`;
    ids.add(id);
    if (typeof device !== "string" || !DEVICE_ID_RE.test(device)) return `tile ${i}: invalid device id`;
    if (typeof type !== "string" || !TYPE_RE.test(type)) return `tile ${i}: invalid panel type`;
    if (typeof key !== "string" || key.length > 100 || /[\u0000-\u001f]/.test(key)) return `tile ${i}: invalid panel key`;
    if (!isInt(w, 1, GRID_COLUMNS) || !isInt(x, 1, GRID_COLUMNS) || x + w - 1 > GRID_COLUMNS) return `tile ${i}: x and w must fit the ${GRID_COLUMNS} columns`;
    if (!isInt(h, 1, MAX_TILE_ROWS) || !isInt(y, 1, MAX_ROWS)) return `tile ${i}: invalid y or h`;
    const opts = validateOpts((t as Record<string, unknown>).opts);
    if (typeof opts === "string") return `tile ${i}: ${opts}`;
    out.push(opts && Object.keys(opts).length ? { id, device, type, key, x, y, w, h, opts } : { id, device, type, key, x, y, w, h });
  }
  // frames: optional (benches saved before frames existed have none)
  const rawFrames = (raw as { frames?: unknown }).frames ?? [];
  if (!Array.isArray(rawFrames)) return "layout.frames must be a list";
  if (rawFrames.length > MAX_FRAMES) return `at most ${MAX_FRAMES} frames per bench`;
  const frames: Frame[] = [];
  const fids = new Set<string>();
  for (const [i, f] of rawFrames.entries()) {
    if (!f || typeof f !== "object") return `frame ${i}: must be an object`;
    const { id, label, x, y, w, h } = f as Record<string, unknown>;
    if (typeof id !== "string" || !TILE_ID_RE.test(id) || fids.has(id)) return `frame ${i}: invalid or duplicate id`;
    fids.add(id);
    if (typeof label !== "string" || label.length > 60 || CTRL_RE.test(label)) return `frame ${i}: invalid label`;
    if (!isInt(w, 1, GRID_COLUMNS) || !isInt(x, 1, GRID_COLUMNS) || x + w - 1 > GRID_COLUMNS) return `frame ${i}: x and w must fit the ${GRID_COLUMNS} columns`;
    if (!isInt(h, 1, MAX_ROWS) || !isInt(y, 1, MAX_ROWS)) return `frame ${i}: invalid y or h`;
    frames.push({ id, label, x, y, w, h });
  }
  return { tiles: out, frames };
}

/** A bench name: trimmed, single line, not empty. */
export function cleanName(raw: unknown): string | null {
  if (typeof raw !== "string") return null;
  const s = raw.replace(/\s+/g, " ").trim().slice(0, MAX_NAME);
  return s ? s : null;
}

export function parseLayout(text: string): BenchLayout {
  try {
    const v = validateLayout(JSON.parse(text));
    return typeof v === "string" ? { tiles: [], frames: [] } : v;
  } catch {
    return { tiles: [], frames: [] };
  }
}

// -- storage (D1, migrations/0002_benches.sql) -------------------------------------------------

export async function listBenches(db: D1Database): Promise<BenchRow[]> {
  return (await db.prepare("SELECT * FROM benches ORDER BY name COLLATE NOCASE, id").all<BenchRow>()).results;
}
export async function getBench(db: D1Database, id: string): Promise<BenchRow | null> {
  return db.prepare("SELECT * FROM benches WHERE id = ?").bind(id).first<BenchRow>();
}
export async function createBench(db: D1Database, name: string, by: string): Promise<string> {
  const id = base64url(crypto.getRandomValues(new Uint8Array(9))); // 12 characters
  await db.prepare("INSERT INTO benches (id, name, created_by, updated_by) VALUES (?, ?, ?, ?)").bind(id, name, by, by).run();
  return id;
}
export async function saveBench(db: D1Database, id: string, name: string | null, lay: BenchLayout | null, by: string): Promise<boolean> {
  const r = await db
    .prepare(
      "UPDATE benches SET name = COALESCE(?, name), layout = COALESCE(?, layout), updated_by = ?, updated_at = strftime('%Y-%m-%dT%H:%M:%fZ', 'now') WHERE id = ?",
    )
    .bind(name, lay ? JSON.stringify(lay) : null, by, id)
    .run();
  return (r.meta.changes ?? 0) > 0;
}
export async function deleteBench(db: D1Database, id: string): Promise<void> {
  await db.prepare("DELETE FROM benches WHERE id = ?").bind(id).run();
}

// -- pages ----------------------------------------------------------------------------------------

/** What the panels need to know about a device (the effective manifest, as on the device page). */
export interface PanelDevice {
  id: string;
  label: string;
  online: boolean;
  read_only: boolean;
  actions: ActionSpec[];
  traits: string[];
  telemetry: TelemetryChannel[];
  telemetry_latest: { t: string; values: Record<string, number | null> } | null;
  last_alert: unknown;
  last_image_id: number | null;
}

export function benchListPage(d: { login: string; csrf: string; benches: BenchRow[]; flash?: Flash }): string {
  const csrf = `<input type="hidden" name="csrf" value="${e(d.csrf)}">`;
  const rows = d.benches
    .map((b) => {
      const n = parseLayout(b.layout).tiles.length;
      return `<tr><td><a href="/benches/${e(b.id)}"><b>${e(b.name)}</b></a></td><td class="mut">${n} panel${n === 1 ? "" : "s"}</td><td class="mut">${e(b.updated_at.slice(0, 16).replace("T", " "))} · ${e(b.updated_by)}</td></tr>`;
    })
    .join("");
  const body = `${flashHtml(d.flash)}<section><h2>Benches</h2>
<p class="mut" style="margin-top:-6px">A bench is a page you arrange yourself, like sitting at a lab bench: e.g. a camera picture in the
middle, a power supply's controls next to it, an instrument's controls on the other side. Each panel belongs to one device;
a bench can mix any devices. Everyone who may use this dashboard sees the same benches.</p>
${rows ? `<div class="scroll"><table><tr><th>Bench</th><th>Panels</th><th>Last change (UTC)</th></tr>${rows}</table></div>` : `<p class="mut">No bench yet.</p>`}
<form method="post" action="/dashboard/benches/new" style="margin-top:12px">${csrf}
<input type="text" name="name" placeholder="Name, e.g. Coffee machine project" maxlength="${MAX_NAME}" required style="width:22em"> <button class="primary">New bench</button></form></section>`;
  return layout("benchlink – benches", body, d.login, d.csrf, "benches");
}

const BENCH_CSS = `
main{max-width:none}
.benchhead [hidden],#benchName[hidden]{display:none!important}
.tile-body>.panel>.ph h3{display:none}
.benchhead{display:flex;gap:10px;align-items:center;flex-wrap:wrap;margin-bottom:12px}
.benchhead h2{font-size:20px;text-transform:none;letter-spacing:0;color:var(--fg);margin:0}
.benchhead .grow{flex:1}
#benchName{font:inherit;font-size:18px;font-weight:600;width:16em;max-width:100%}
#saveState{font-size:12px}
.benchwrap{display:flex;gap:16px;align-items:flex-start}
.benchwrap>.bench{flex:1;min-width:0}
.bench{display:grid;grid-template-columns:repeat(${GRID_COLUMNS},minmax(0,1fr));grid-auto-rows:24px;gap:12px;position:relative;min-height:120px;padding-top:6px}
.tile{background:var(--card);border:1px solid var(--line);border-radius:10px;display:flex;flex-direction:column;min-width:0;min-height:0;overflow:hidden;position:relative;z-index:1}
.tile-head{display:flex;align-items:center;gap:6px;padding:6px 10px;border-bottom:1px solid var(--line);font-size:12px;color:var(--mut);white-space:nowrap}
.tile-head a{color:var(--fg);font-weight:600;text-decoration:none}.tile-head .t{overflow:hidden;text-overflow:ellipsis;flex:1}
.tile-head .tb{display:none;padding:0 7px;line-height:20px;font-size:13px}
.tile-body{flex:1;min-height:0;overflow:auto;padding:10px 12px}
.tile-body>.panel{border:0;padding:0;background:none}
.resize{display:none;position:absolute;right:2px;bottom:2px;width:16px;height:16px;cursor:nwse-resize;border-right:3px solid var(--accent);border-bottom:3px solid var(--accent);border-radius:0 0 6px 0;touch-action:none}
/* frames: a labelled rectangle in the gaps around the tiles it holds; only its label and corner take clicks */
.frame{position:relative;z-index:2;margin:-7px;border:2px solid var(--line);border-radius:14px;pointer-events:none}
.frame .fl{position:absolute;top:-11px;left:14px;max-width:calc(100% - 28px);display:flex;gap:4px;align-items:center;background:var(--bg);padding:0 6px;font-size:12px;font-weight:600;color:var(--mut);white-space:nowrap;pointer-events:auto;border-radius:6px}
.frame .fl span{overflow:hidden;text-overflow:ellipsis}
.frame .fl button{display:none;padding:0 6px;line-height:18px;font-size:12px}
.frame .resize{pointer-events:auto}
.bench.editing{background-image:linear-gradient(to right,var(--line) 1px,transparent 1px);background-size:calc((100% + 12px)/${GRID_COLUMNS}) 36px;border-radius:6px}
.bench.editing .tile{border-style:dashed;border-color:var(--accent);box-shadow:0 1px 6px rgba(0,0,0,.08)}
.bench.editing .tile-head{cursor:move;background:var(--bg);user-select:none;touch-action:none}
.bench.editing .tile-head .tb,.bench.editing .resize,.bench.editing .frame .fl button{display:inline-block}
.bench.editing .frame{border-color:var(--accent);border-style:dashed}
.bench.editing .frame .fl{cursor:move;color:var(--accent);user-select:none;touch-action:none}
.bench.editing .tile-body{pointer-events:none;opacity:.85}
.bench.editing .tile.slim .tile-head .tb:not(.rm){display:none}/* small tiles: remove only; the corner resizes */
.tile.dragging,.frame.dragging{opacity:.75;z-index:5;outline:2px solid var(--accent)}
.tile.missing .tile-body{color:var(--mut)}
.dropghost{z-index:4;border:2px dashed var(--accent);border-radius:10px;background:color-mix(in srgb,var(--accent) 12%,transparent);pointer-events:none}
#stopLog:empty{display:none}#stopLog{font-size:13px;margin:-4px 0 12px}
.bench-empty{grid-column:1/-1;grid-row:1/span 4;display:flex;align-items:center;justify-content:center;border:2px dashed var(--line);border-radius:10px;color:var(--mut);text-align:center;padding:16px}
/* the library: every element of every device, to drag onto the bench or click */
#library{width:300px;flex:none;position:sticky;top:12px;max-height:calc(100vh - 24px);overflow:auto;background:var(--card);border:1px solid var(--line);border-radius:10px;padding:12px}
#library[hidden]{display:none}
#library h3{margin:0 0 6px;font-size:15px}
#libSearch{width:100%;box-sizing:border-box;margin-bottom:8px}
#library .dev{border-top:1px solid var(--line);padding:8px 0}#library .dev:first-of-type{border-top:0}
#library .kind{font-size:11px;color:var(--mut);text-transform:uppercase;letter-spacing:.05em;margin:8px 0 4px}
#library .cards{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px}
.lcard{display:flex;flex-direction:column;align-items:stretch;gap:4px;padding:6px;font-size:12px;text-align:left;cursor:grab;background:var(--bg);border:1px solid var(--line);border-radius:8px}
.lcard:hover{border-color:var(--accent)}
.lcard .pv{width:100%;height:auto;aspect-ratio:5/3}
.lcard .lt{line-height:1.25;overflow:hidden;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical}
.lcard .used{color:var(--mut);font-size:11px}
#libClose{float:right;padding:0 8px}
@media (max-width:900px){
  /* phones and small tablets: reading order (top to bottom, left to right), small elements two per row,
     frames as headings over the elements they hold */
  .benchwrap{display:block}
  .bench{display:flex;flex-wrap:wrap;gap:10px;padding-top:0}
  .bench .tile{width:100%;max-height:none}
  .bench .tile.half{width:calc(50% - 5px)}
  .bench .tile-body{overflow:visible}
  .bench .frame{width:100%;margin:8px 0 0;border:0;border-bottom:2px solid var(--line);border-radius:0;pointer-events:auto}
  .bench .frame .fl{position:static;background:none;padding:0 0 4px;font-size:14px;color:var(--fg)}
  .bench .resize,.bench.editing .resize{display:none}
  .bench.editing .tile-head,.bench.editing .frame .fl{cursor:default}
  .bench .panel.picp .pic{flex:none;aspect-ratio:16/10}
  .bench .dropghost{display:none}
  #library{position:fixed;inset:auto 0 0 0;width:auto;max-height:70vh;border-radius:12px 12px 0 0;z-index:20;box-shadow:0 -4px 20px rgba(0,0,0,.25)}
}
`;

export function benchPage(d: { login: string; csrf: string; bench: BenchRow; devices: PanelDevice[]; edit: boolean; flash?: Flash }): string {
  const lay = parseLayout(d.bench.layout);
  const data = {
    id: d.bench.id, name: d.bench.name, csrf: d.csrf, layout: lay, devices: d.devices, edit: d.edit,
    columns: GRID_COLUMNS, maxTiles: MAX_TILES, maxTileRows: MAX_TILE_ROWS, maxRows: MAX_ROWS, maxFrames: MAX_FRAMES,
  };
  const csrf = `<input type="hidden" name="csrf" value="${e(d.csrf)}">`;
  const body = `<style>${PANELS_CSS}${BENCH_CSS}</style>
<p style="margin:0 0 12px"><a href="/benches">← All benches</a></p>
${flashHtml(d.flash)}
<div class="benchhead"><h2 id="benchTitle">${e(d.bench.name)}</h2><input id="benchName" type="text" maxlength="${MAX_NAME}" value="${e(d.bench.name)}" hidden aria-label="Bench name">
<span id="saveState" class="mut"></span><span class="grow"></span>
<button id="addBtn" type="button" hidden>+ Add</button>
<button id="frameBtn" type="button" hidden title="A labelled rectangle around elements that belong together">+ Frame</button>
<button id="editBtn" type="button">Edit layout</button>
<button id="stopBtn" class="stop big" type="button" title="Emergency stop for every device on this bench">EMERGENCY STOP bench</button></div>
<div id="stopLog"></div>
<div class="benchwrap"><div id="bench" class="bench" data-bench="${e(d.bench.id)}"></div>
<aside id="library" hidden aria-label="Library"><button type="button" id="libClose" title="Close the library">✕</button><h3>Library</h3>
<p class="mut" style="margin:0 0 8px;font-size:12px">Drag an element onto the bench, or click it to add it at the bottom. Elements can be added more than once.</p>
<input id="libSearch" type="search" placeholder="Search, e.g. voltage, camera" aria-label="Search the library"><div id="libList"></div></aside></div>
<details class="section" style="margin-top:20px"><summary>Manage bench</summary>
<p class="mut" style="font-size:13px">Created ${e(d.bench.created_at.slice(0, 16).replace("T", " "))} by ${e(d.bench.created_by)}; last change ${e(d.bench.updated_at.slice(0, 16).replace("T", " "))} by ${e(d.bench.updated_by)} (UTC).</p>
<form method="post" action="/dashboard/benches/delete">${csrf}<input type="hidden" name="bench_id" value="${e(d.bench.id)}">
<button onclick="return confirm('Delete this bench? The devices and their data stay.')">Delete bench</button>
<span class="mut" style="font-size:12px">Only the arrangement is deleted; devices, history and the audit log stay.</span></form></details>
<p class="mut" style="font-size:12px">Every control here is queued with Claude's requests and appears in the audit log as <code>dashboard:${e(d.login)}</code>. Values refresh every 2 s while this tab is visible.</p>
<script type="application/json" id="data">${JSON.stringify(data).replace(/</g, "\\u003c")}</script>
<script>${PANELS_JS}
${BENCH_JS}</script>`;
  return layout(`benchlink – ${d.bench.name}`, body, d.login, d.csrf, "benches");
}

const BENCH_JS = String.raw`
const B = JSON.parse(document.getElementById("data").textContent);
const $ = (s) => document.querySelector(s);
const el = BLP.el;
const grid = $("#bench");
const devs = new Map(B.devices.map((d) => [d.id, Object.assign(d, { csrf: B.csrf })]));
const COLS = B.columns, ROW = 24, GAP = 12;
// default size of a new element: columns, rows (24 px each plus the 12 px gap)
function sizeOf(p) {
  if (p.type === "power_setpoint") return p.opts && p.opts.style === "knob" ? [3, 7] : [4, 5];
  return { picture: [6, 12], power_output: [5, 11], power_switch: [3, 3], value: [2, 3], readouts: [4, 4], action: [3, 6] }[p.type] || [4, 6];
}
let tiles = B.layout.tiles.map((t) => ({ ...t }));
let frames = (B.layout.frames || []).map((f) => ({ ...f }));
let editing = false;
const stacked = () => window.matchMedia("(max-width:900px)").matches; // narrow screens: reading order
const newId = () => Math.random().toString(36).slice(2, 10);

// -- rendering ------------------------------------------------------------------------------------
const nodes = new Map(); // tile or frame id -> element
function place(n, t) { n.style.gridColumn = t.x + " / span " + t.w; n.style.gridRow = t.y + " / span " + t.h; }
const headTitle = (p) => p.title.replace(/ \((slider|knob)\)$/, "");
function panelFor(t) {
  const dev = devs.get(t.device);
  if (!dev) return { dev: null, p: null };
  let p = BLP.panelsFor(dev, "bench").find((q) => q.type === t.type && q.key === t.key && (!q.opts || !q.opts.style || (t.opts && t.opts.style) === q.opts.style)) ||
    BLP.panelsFor(dev, "bench").find((q) => q.type === t.type && q.key === t.key);
  // a supply with several outputs and no declared ids learns them from its first status: until then
  // its saved elements are shown for the output they name
  if (!p && BLP.isPower(dev) && (t.type === "power_switch" || t.type === "power_setpoint"))
    p = { type: t.type, key: t.key, title: t.type === "power_switch" ? "Output switch " + t.key : "Setpoint " + t.key.replace(":", " ") };
  return { dev, p: p ? { ...p, opts: { ...(p.opts || {}), ...(t.opts || {}) } } : null };
}
function tileNode(t) {
  const { dev, p } = panelFor(t);
  const head = el("div", { class: "tile-head" },
    el("span", { class: "dot" + (dev && dev.online ? " on" : "") }),
    el("span", { class: "t" }, dev ? el("a", { href: "/devices/" + encodeURIComponent(t.device), title: dev.label || "" }, t.device) : t.device, " · ", p ? headTitle(p) : t.type),
    el("button", { type: "button", class: "tb", title: "Narrower", onclick: () => resizeBy(t, -1, 0) }, "◂"),
    el("button", { type: "button", class: "tb", title: "Wider", onclick: () => resizeBy(t, 1, 0) }, "▸"),
    el("button", { type: "button", class: "tb", title: "Lower", onclick: () => resizeBy(t, 0, -1) }, "▴"),
    el("button", { type: "button", class: "tb", title: "Taller", onclick: () => resizeBy(t, 0, 1) }, "▾"),
    el("button", { type: "button", class: "tb rm", title: "Remove from the bench", onclick: () => remove(t) }, "✕"));
  let content;
  if (!dev) content = el("p", {}, "Device '" + t.device + "' no longer exists. Remove this element in Edit layout.");
  else if (!p) content = el("p", {}, dev.actions.length ? "'" + t.device + "' does not offer this element any more (" + t.type + " " + t.key + ")." : "'" + t.device + "' has not connected yet; its elements appear once it has.");
  // each panel gets its own copy of the device's state (panels update online/read_only as they poll)
  else content = BLP.render(p, { ...dev }, {});
  const n = el("div", { class: "tile" + (p ? "" : " missing"), "data-tile": t.id, "data-panel-type": t.type }, head, el("div", { class: "tile-body" }, content), el("div", { class: "resize", title: "Drag to resize" }));
  head.addEventListener("pointerdown", (ev) => startDrag(ev, t, "move"));
  n.querySelector(".resize").addEventListener("pointerdown", (ev) => startDrag(ev, t, "resize"));
  // keep the online dot of the tile current (the panels poll the same request)
  if (dev) BLP.live(dev.id, (d) => head.querySelector(".dot").classList.toggle("on", d.online), head);
  place(n, t);
  return n;
}
function frameNode(f) {
  const label = el("span", {}, f.label || "Frame");
  const fl = el("div", { class: "fl" }, label,
    el("button", { type: "button", title: "Rename", onclick: () => { const v = prompt("Frame label", f.label); if (v != null) { f.label = v.slice(0, 60); label.textContent = f.label || "Frame"; save(); } } }, "✎"),
    el("button", { type: "button", title: "Remove the frame (the elements stay)", onclick: () => { frames = frames.filter((x) => x !== f); nodes.get(f.id)?.remove(); nodes.delete(f.id); save(); } }, "✕"));
  const n = el("div", { class: "frame", "data-frame": f.id }, fl, el("div", { class: "resize", title: "Drag to resize" }));
  fl.addEventListener("pointerdown", (ev) => startDrag(ev, f, "move", true));
  n.querySelector(".resize").addEventListener("pointerdown", (ev) => startDrag(ev, f, "resize", true));
  place(n, f);
  return n;
}
const emptyNote = el("div", { class: "bench-empty" }, "This bench is empty. Press “Edit layout”, then drag elements from the library.");
function showEmpty() { if (!tiles.length) grid.append(emptyNote); else emptyNote.remove(); }
function renderAll() {
  grid.textContent = "";
  nodes.clear();
  for (const f of frames) { const n = frameNode(f); nodes.set(f.id, n); grid.append(n); }
  for (const t of tiles) { const n = tileNode(t); nodes.set(t.id, n); grid.append(n); }
  showEmpty(); readingOrder();
}
function relayout() { for (const t of [...tiles, ...frames]) { const n = nodes.get(t.id); if (n) place(n, t); } readingOrder(); }

// On narrow screens the bench is one column in reading order: blocks (frames and loose elements)
// top to bottom, left to right; a frame's label first, then the elements inside it. Small elements
// (up to 4 columns wide) take half a row.
const inside = (t, f) => { const cx = t.x + t.w / 2, cy = t.y + t.h / 2; return cx > f.x && cx < f.x + f.w && cy > f.y && cy < f.y + f.h; };
function readingOrder() {
  const byPos = (a, b) => a.y - b.y || a.x - b.x;
  const owner = new Map(tiles.map((t) => [t.id, frames.filter((f) => inside(t, f)).sort((a, b) => a.w * a.h - b.w * b.h)[0] || null]));
  const blocks = [...frames, ...tiles.filter((t) => !owner.get(t.id))].sort(byPos);
  let i = 0;
  for (const b of blocks) {
    const n = nodes.get(b.id); if (n) n.style.order = String(i++);
    if (frames.includes(b)) for (const t of tiles.filter((x) => owner.get(x.id) === b).sort(byPos)) { const m = nodes.get(t.id); if (m) m.style.order = String(i++); }
  }
  for (const t of tiles) { const n = nodes.get(t.id); if (n) { n.classList.toggle("half", t.w <= 4); n.classList.toggle("slim", t.w <= 3); } }
}

// -- layout rules: tiles never overlap; a moved or resized tile pushes the others down -------------
const overlaps = (a, b) => a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h;
function settle(first) {
  const firsts = (Array.isArray(first) ? first : [first]).filter(Boolean);
  const order = [...firsts, ...tiles.filter((t) => !firsts.includes(t)).sort((a, b) => a.y - b.y || a.x - b.x)];
  const placed = [];
  for (const t of order) {
    for (let guard = 0; guard < 500; guard++) {
      const hit = placed.find((o) => overlaps(o, t));
      if (!hit) break;
      t.y = hit.y + hit.h;
    }
    placed.push(t);
  }
  // pull loose tiles up into free rows above them; tiles inside a frame stay where they were put
  for (const t of [...tiles].sort((a, b) => a.y - b.y)) {
    if (frames.some((f) => inside(t, f))) continue;
    while (t.y > 1) { t.y--; if (tiles.some((o) => o !== t && overlaps(o, t))) { t.y++; break; } }
  }
}
const clampBox = (t, maxH) => { t.w = Math.max(1, Math.min(COLS, t.w)); t.x = Math.max(1, Math.min(COLS - t.w + 1, t.x)); t.h = Math.max(1, Math.min(maxH, t.h)); t.y = Math.max(1, Math.min(B.maxRows, t.y)); };
function resizeBy(t, dw, dh) { t.w += dw; t.h += dh; clampBox(t, B.maxTileRows); settle(t); relayout(); save(); }
// only the tile concerned is added or removed: the others keep their state (e.g. a running auto refresh)
function remove(t) { tiles = tiles.filter((x) => x !== t); nodes.get(t.id)?.remove(); nodes.delete(t.id); settle(null); relayout(); showEmpty(); save(); }

// drag a tile's header or a frame's label to move, the corner to resize; positions snap to the grid.
// A frame takes the tiles inside it along.
function startDrag(ev, t, mode, isFrame) {
  if (!editing || stacked() || ev.button > 0 || ev.target.closest("button")) return;
  ev.preventDefault();
  const n = nodes.get(t.id), r = grid.getBoundingClientRect();
  const colW = (r.width + GAP) / COLS, rowH = ROW + GAP;
  const start = { px: ev.clientX, py: ev.clientY, x: t.x, y: t.y, w: t.w, h: t.h };
  const carried = isFrame && mode === "move" ? tiles.filter((x) => inside(x, t)).map((x) => ({ x, sx: x.x, sy: x.y })) : [];
  n.classList.add("dragging");
  n.setPointerCapture(ev.pointerId);
  const move = (e2) => {
    const dc = Math.round((e2.clientX - start.px) / colW), dr = Math.round((e2.clientY - start.py) / rowH);
    if (mode === "move") { t.x = start.x + dc; t.y = start.y + dr; } else { t.w = start.w + dc; t.h = start.h + dr; }
    clampBox(t, isFrame ? B.maxRows : B.maxTileRows); place(n, t);
    for (const c of carried) { c.x.x = c.sx + (t.x - start.x); c.x.y = c.sy + (t.y - start.y); clampBox(c.x, B.maxTileRows); place(nodes.get(c.x.id), c.x); }
  };
  const up = () => {
    n.removeEventListener("pointermove", move); n.removeEventListener("pointerup", up); n.removeEventListener("pointercancel", up);
    n.classList.remove("dragging");
    if (t.x !== start.x || t.y !== start.y || t.w !== start.w || t.h !== start.h) { if (!isFrame) settle(t); else if (carried.length) settle(carried.map((c) => c.x)); relayout(); save(); }
  };
  n.addEventListener("pointermove", move); n.addEventListener("pointerup", up); n.addEventListener("pointercancel", up);
}

// -- saving ---------------------------------------------------------------------------------------
let saveTimer = null, saving = false, pending = false;
const state = $("#saveState");
function save() { state.textContent = "saving…"; state.className = "mut"; clearTimeout(saveTimer); saveTimer = setTimeout(doSave, 400); }
async function doSave() {
  if (saving) { pending = true; return; }
  saving = true;
  const name = $("#benchName").value.trim();
  try {
    const r = await fetch("/dashboard/api/benches/" + encodeURIComponent(B.id), {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": B.csrf },
      body: JSON.stringify({ name: name || undefined, layout: { tiles, frames } }),
    });
    const res = await r.json().catch(() => ({ ok: false, error: "HTTP " + r.status }));
    state.textContent = res.ok ? "saved" : "not saved: " + res.error;
    state.className = res.ok ? "mut" : "bad";
    if (res.ok && name) { $("#benchTitle").textContent = name; document.title = "benchlink – " + name; }
  } catch (err) { state.textContent = "not saved: " + err; state.className = "bad"; }
  saving = false;
  if (pending) { pending = false; doSave(); }
}

// -- edit mode, library ---------------------------------------------------------------------------
const lib = $("#library");
function setEditing(on) {
  editing = on;
  grid.classList.toggle("editing", on);
  $("#editBtn").textContent = on ? "Done" : "Edit layout";
  $("#editBtn").classList.toggle("primary", on);
  $("#addBtn").hidden = !on; $("#frameBtn").hidden = !on;
  $("#benchName").hidden = !on; $("#benchTitle").hidden = on;
  // the library is open while editing on wide screens; on phones it opens with "+ Add"
  lib.hidden = !on || stacked();
  if (on) fillLibrary();
}
$("#editBtn").addEventListener("click", () => setEditing(!editing));
$("#benchName").addEventListener("input", save);
$("#addBtn").addEventListener("click", () => { lib.hidden = !lib.hidden; if (!lib.hidden) { fillLibrary(); lib.scrollIntoView({ block: "nearest" }); } });
$("#libClose").addEventListener("click", () => { lib.hidden = true; });
$("#libSearch").addEventListener("input", () => fillLibrary());
const GROUPS = [["Panels", ["power_output", "picture", "readouts"]], ["Controls", ["power_switch", "power_setpoint"]], ["Values", ["value"]], ["Actions", ["action"]]];
const watched = new Set();
function fillLibrary() {
  // power supplies: the page's model learns their outputs; the library follows when they change
  for (const dev of devs.values()) if (BLP.isPower(dev) && !watched.has(dev.id)) {
    watched.add(dev.id);
    BLP.powerModel({ ...dev }).onIds(() => { if (!lib.hidden) fillLibrary(); });
  }
  const list = $("#libList"), q = $("#libSearch").value.trim().toLowerCase();
  list.textContent = "";
  for (const dev of devs.values()) {
    const all = BLP.panelsFor(dev, "bench").filter((p) => !q || (dev.id + " " + (dev.label || "") + " " + p.title + " " + p.type).toLowerCase().includes(q));
    if (q && !all.length) continue;
    const box = el("div", { class: "dev" }, el("b", {}, dev.id), dev.label ? el("span", { class: "mut" }, " " + dev.label) : null, dev.online ? null : el("span", { class: "mut" }, " · offline"));
    if (!all.length) box.append(el("div", { class: "mut", style: "font-size:12px" }, dev.actions.length ? "no elements" : "has not connected yet"));
    for (const [label, types] of GROUPS) {
      const group = all.filter((p) => types.includes(p.type));
      if (!group.length) continue;
      const cards = el("div", { class: "cards" });
      for (const p of group) {
        const id = dev.id + "|" + p.type + "|" + p.key + (p.opts && p.opts.style ? "|" + p.opts.style : "");
        const used = tiles.filter((t) => t.device === dev.id && t.type === p.type && t.key === p.key && ((t.opts && t.opts.style) || null) === ((p.opts && p.opts.style) || null)).length;
        const card = el("button", { type: "button", class: "lcard", draggable: "true", "data-add": id, title: "Drag onto the bench, or click to add at the bottom", onclick: () => add(dev, p) },
          BLP.preview(p, dev), el("span", { class: "lt" }, p.title), used ? el("span", { class: "used" }, "on this bench" + (used > 1 ? " ×" + used : "")) : null);
        card.addEventListener("dragstart", (ev) => { ev.dataTransfer.setData("text/plain", id); ev.dataTransfer.effectAllowed = "copy"; dragging = { dev, p }; });
        card.addEventListener("dragend", () => { dragging = null; ghost.remove(); });
        cards.append(card);
      }
      box.append(el("div", { class: "kind" }, label), cards);
    }
    list.append(box);
  }
  if (!devs.size) list.append(el("p", { class: "mut" }, "No devices yet: add one on the Devices page."));
  else if (!list.children.length) list.append(el("p", { class: "mut" }, "Nothing matches."));
}
function add(dev, p, at) {
  if (tiles.length >= B.maxTiles) { state.textContent = "a bench holds at most " + B.maxTiles + " elements"; state.className = "bad"; return; }
  const [w, h] = sizeOf(p);
  const t = { id: newId(), device: dev.id, type: p.type, key: p.key, x: at ? at.x : 1, y: at ? at.y : tiles.reduce((m, o) => Math.max(m, o.y + o.h), 1), w, h };
  if (p.opts && Object.keys(p.opts).length) t.opts = { ...p.opts };
  clampBox(t, B.maxTileRows);
  tiles.push(t); settle(t);
  const n = tileNode(t); nodes.set(t.id, n); grid.append(n);
  relayout(); showEmpty(); save(); fillLibrary();
  if (!at) n.scrollIntoView({ block: "nearest", behavior: "smooth" });
  if (stacked()) lib.hidden = true;
}
// drag a library card over the bench: a ghost shows where it lands
let dragging = null;
const ghost = el("div", { class: "dropghost" });
function cellAt(ev, w) {
  const r = grid.getBoundingClientRect(), colW = (r.width + GAP) / COLS, rowH = ROW + GAP;
  const x = Math.floor((ev.clientX - r.left) / colW) + 1 - Math.floor(w / 2), y = Math.floor((ev.clientY - r.top) / rowH) + 1;
  return { x: Math.max(1, Math.min(COLS - w + 1, x)), y: Math.max(1, y) };
}
grid.addEventListener("dragover", (ev) => {
  if (!dragging || !editing) return;
  ev.preventDefault(); ev.dataTransfer.dropEffect = "copy";
  const [w, h] = sizeOf(dragging.p), c = cellAt(ev, w);
  place(ghost, { x: c.x, y: c.y, w, h });
  if (!ghost.isConnected) grid.append(ghost);
});
grid.addEventListener("dragleave", (ev) => { if (!grid.contains(ev.relatedTarget)) ghost.remove(); });
grid.addEventListener("drop", (ev) => {
  if (!dragging || !editing) return;
  ev.preventDefault(); ghost.remove();
  const d = dragging; dragging = null;
  add(d.dev, d.p, cellAt(ev, sizeOf(d.p)[0]));
});
$("#frameBtn").addEventListener("click", () => {
  if (frames.length >= B.maxFrames) { state.textContent = "a bench holds at most " + B.maxFrames + " frames"; state.className = "bad"; return; }
  const label = prompt("Label of the frame, e.g. Power supply", "");
  if (label == null) return;
  const bottom = tiles.reduce((m, o) => Math.max(m, o.y + o.h), 1);
  const f = { id: newId(), label: label.slice(0, 60), x: 1, y: bottom, w: 6, h: 8 };
  frames.push(f);
  const n = frameNode(f); nodes.set(f.id, n); grid.append(n);
  relayout(); save();
  n.scrollIntoView({ block: "nearest", behavior: "smooth" });
});
window.matchMedia("(max-width:900px)").addEventListener("change", () => { if (editing) lib.hidden = stacked(); });

// -- emergency stop for every device on the bench --------------------------------------------------
$("#stopBtn").addEventListener("click", async () => {
  const ids = [...new Set(tiles.map((t) => t.device))].filter((id) => devs.has(id));
  const log = $("#stopLog");
  if (!ids.length) { log.textContent = "No devices on this bench."; return; }
  log.textContent = "Stopping " + ids.join(", ") + "…";
  const res = await Promise.all(ids.map((id) => BLP.call(devs.get(id), "emergency_stop", {})));
  log.textContent = "";
  log.append(...ids.map((id, i) => el("div", { class: res[i].ok ? "ok" : "bad" }, id + ": " + (res[i].ok ? "stopped" : "FAILED (" + res[i].error + ")"))));
});

renderAll();
setEditing(B.edit);
`;
