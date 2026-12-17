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
}
export interface BenchLayout {
  tiles: Tile[];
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
    out.push({ id, device, type, key, x, y, w, h });
  }
  return { tiles: out };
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
    return typeof v === "string" ? { tiles: [] } : v;
  } catch {
    return { tiles: [] };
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
#picker .kind{font-size:12px;color:var(--mut);margin:6px 0 0}
.benchhead{display:flex;gap:10px;align-items:center;flex-wrap:wrap;margin-bottom:12px}
.benchhead h2{font-size:20px;text-transform:none;letter-spacing:0;color:var(--fg);margin:0}
.benchhead .grow{flex:1}
#benchName{font:inherit;font-size:18px;font-weight:600;width:16em}
#saveState{font-size:12px}
.bench{display:grid;grid-template-columns:repeat(${GRID_COLUMNS},minmax(0,1fr));grid-auto-rows:24px;gap:12px;position:relative;min-height:120px}
.tile{background:var(--card);border:1px solid var(--line);border-radius:10px;display:flex;flex-direction:column;min-width:0;min-height:0;overflow:hidden;position:relative}
.tile-head{display:flex;align-items:center;gap:6px;padding:6px 10px;border-bottom:1px solid var(--line);font-size:12px;color:var(--mut);white-space:nowrap}
.tile-head a{color:var(--fg);font-weight:600;text-decoration:none}.tile-head .t{overflow:hidden;text-overflow:ellipsis;flex:1}
.tile-head .tb{display:none;padding:0 7px;line-height:20px;font-size:13px}
.tile-body{flex:1;min-height:0;overflow:auto;padding:10px 12px}
.tile-body>.panel{border:0;padding:0;background:none}
.tile .resize{display:none;position:absolute;right:2px;bottom:2px;width:16px;height:16px;cursor:nwse-resize;border-right:3px solid var(--accent);border-bottom:3px solid var(--accent);border-radius:0 0 6px 0}
.bench.editing{background-image:linear-gradient(to right,var(--line) 1px,transparent 1px);background-size:calc((100% + 12px)/${GRID_COLUMNS}) 36px;border-radius:6px}
.bench.editing .tile{border-style:dashed;border-color:var(--accent);box-shadow:0 1px 6px rgba(0,0,0,.08)}
.bench.editing .tile-head{cursor:move;background:var(--bg);user-select:none;touch-action:none}
.bench.editing .tile-head .tb,.bench.editing .tile .resize{display:inline-block}
.bench.editing .tile-body{pointer-events:none;opacity:.85}
.tile.dragging{opacity:.75;z-index:5;outline:2px solid var(--accent)}
.tile.missing .tile-body{color:var(--mut)}
#picker{max-width:720px;width:92vw;border:1px solid var(--line);border-radius:10px;background:var(--card);color:var(--fg);padding:16px}
#picker::backdrop{background:rgba(0,0,0,.4)}
#picker .dev{border-top:1px solid var(--line);padding:8px 0}#picker .dev:first-of-type{border-top:0}
#picker .opts{display:flex;flex-wrap:wrap;gap:6px;margin-top:6px}
#picker .opts button{font-size:13px}
#stopLog:empty{display:none}#stopLog{font-size:13px;margin:-4px 0 12px}
.bench-empty{grid-column:1/-1;grid-row:1/span 4;display:flex;align-items:center;justify-content:center;border:2px dashed var(--line);border-radius:10px;color:var(--mut);text-align:center;padding:16px}
@media (max-width:900px){
  .bench{grid-template-columns:1fr;grid-auto-rows:auto}
  .bench .tile{grid-column:1/-1!important;grid-row:auto!important;max-height:none}
  .bench .tile-body{overflow:visible}
  /* stacked: no dragging or corner resizing; Edit/Done, add, remove and the size buttons stay */
  .bench.editing .tile .resize{display:none}
  .bench.editing .tile-head{cursor:default}
}
`;

export function benchPage(d: { login: string; csrf: string; bench: BenchRow; devices: PanelDevice[]; edit: boolean; flash?: Flash }): string {
  const lay = parseLayout(d.bench.layout);
  const data = { id: d.bench.id, name: d.bench.name, csrf: d.csrf, layout: lay, devices: d.devices, edit: d.edit, columns: GRID_COLUMNS, maxTiles: MAX_TILES, maxTileRows: MAX_TILE_ROWS, maxRows: MAX_ROWS };
  const csrf = `<input type="hidden" name="csrf" value="${e(d.csrf)}">`;
  const body = `<style>${PANELS_CSS}${BENCH_CSS}</style>
<p style="margin:0 0 12px"><a href="/benches">← All benches</a></p>
${flashHtml(d.flash)}
<div class="benchhead"><h2 id="benchTitle">${e(d.bench.name)}</h2><input id="benchName" type="text" maxlength="${MAX_NAME}" value="${e(d.bench.name)}" hidden aria-label="Bench name">
<span id="saveState" class="mut"></span><span class="grow"></span>
<button id="addBtn" type="button" hidden>+ Add panel</button>
<button id="editBtn" type="button">Edit layout</button>
<button id="stopBtn" class="stop big" type="button" title="Emergency stop for every device on this bench">EMERGENCY STOP bench</button></div>
<div id="stopLog"></div>
<div id="bench" class="bench" data-bench="${e(d.bench.id)}"></div>
<dialog id="picker"><h3 style="margin-top:0">Add a panel</h3><p class="mut" style="margin-top:-6px;font-size:13px">Panels each device offers, from its traits and actions.</p><div id="pickerList"></div>
<p style="text-align:right;margin-bottom:0"><button type="button" id="pickerClose">Close</button></p></dialog>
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

// Default size of a new tile per panel type (columns, rows of 24 px + 12 px gap).
const BENCH_JS = String.raw`
const B = JSON.parse(document.getElementById("data").textContent);
const $ = (s) => document.querySelector(s);
const el = BLP.el;
const grid = $("#bench");
const devs = new Map(B.devices.map((d) => [d.id, Object.assign(d, { csrf: B.csrf })]));
const SIZE = { picture: [6, 12], power_output: [5, 11], readouts: [4, 4], action: [3, 6] };
const COLS = B.columns, ROW = 24, GAP = 12;
let tiles = B.layout.tiles.map((t) => ({ ...t }));
let editing = false;

// -- rendering ------------------------------------------------------------------------------------
const nodes = new Map(); // tile id -> element
function place(n, t) { n.style.gridColumn = t.x + " / span " + t.w; n.style.gridRow = t.y + " / span " + t.h; }
function panelFor(t) {
  const dev = devs.get(t.device);
  if (!dev) return { dev: null, p: null };
  return { dev, p: BLP.panelsFor(dev, "bench").find((p) => p.type === t.type && p.key === t.key) || null };
}
function tileNode(t) {
  const { dev, p } = panelFor(t);
  const head = el("div", { class: "tile-head" },
    el("span", { class: "dot" + (dev && dev.online ? " on" : "") }),
    el("span", { class: "t" }, dev ? el("a", { href: "/devices/" + encodeURIComponent(t.device), title: dev.label || "" }, t.device) : t.device, " · ", p ? p.title : t.type),
    el("button", { type: "button", class: "tb", title: "Narrower", onclick: () => resizeBy(t, -1, 0) }, "◂"),
    el("button", { type: "button", class: "tb", title: "Wider", onclick: () => resizeBy(t, 1, 0) }, "▸"),
    el("button", { type: "button", class: "tb", title: "Lower", onclick: () => resizeBy(t, 0, -1) }, "▴"),
    el("button", { type: "button", class: "tb", title: "Taller", onclick: () => resizeBy(t, 0, 1) }, "▾"),
    el("button", { type: "button", class: "tb", title: "Remove from the bench", onclick: () => remove(t) }, "✕"));
  let content;
  if (!dev) content = el("p", {}, "Device '" + t.device + "' no longer exists. Remove this panel in Edit layout.");
  else if (!p) content = el("p", {}, dev.actions.length ? "'" + t.device + "' does not offer this panel any more (" + t.type + " " + t.key + ")." : "'" + t.device + "' has not connected yet; its panels appear once it has.");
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
const emptyNote = el("div", { class: "bench-empty" }, "This bench is empty. Press “Edit layout”, then “+ Add panel”.");
function showEmpty() { if (!tiles.length) grid.append(emptyNote); else emptyNote.remove(); }
function renderAll() {
  grid.textContent = "";
  nodes.clear();
  for (const t of tiles) { const n = tileNode(t); nodes.set(t.id, n); grid.append(n); }
  showEmpty();
}
function relayout() { for (const t of tiles) { const n = nodes.get(t.id); if (n) place(n, t); } }

// -- layout rules: nothing overlaps; a moved or resized tile pushes the others down ----------------
const overlaps = (a, b) => a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h;
function settle(first) {
  const order = [first, ...tiles.filter((t) => t !== first).sort((a, b) => a.y - b.y || a.x - b.x)].filter(Boolean);
  const placed = [];
  for (const t of order) {
    for (let guard = 0; guard < 500; guard++) {
      const hit = placed.find((o) => overlaps(o, t));
      if (!hit) break;
      t.y = hit.y + hit.h;
    }
    placed.push(t);
  }
  // pull everything up into free rows above it
  for (const t of [...tiles].sort((a, b) => a.y - b.y)) {
    while (t.y > 1) { t.y--; if (tiles.some((o) => o !== t && overlaps(o, t))) { t.y++; break; } }
  }
}
const clampTile = (t) => { t.w = Math.max(1, Math.min(COLS, t.w)); t.x = Math.max(1, Math.min(COLS - t.w + 1, t.x)); t.h = Math.max(1, Math.min(B.maxTileRows, t.h)); t.y = Math.max(1, Math.min(B.maxRows, t.y)); };
function resizeBy(t, dw, dh) { t.w += dw; t.h += dh; clampTile(t); settle(t); relayout(); save(); }
// only the tile concerned is added or removed: the others keep their state (e.g. a running auto refresh)
function remove(t) { tiles = tiles.filter((x) => x !== t); nodes.get(t.id)?.remove(); nodes.delete(t.id); settle(null); relayout(); showEmpty(); save(); }

// drag the header to move, the corner to resize; positions snap to the grid
const stacked = () => window.matchMedia("(max-width:900px)").matches; // narrow screens stack the panels
function startDrag(ev, t, mode) {
  if (!editing || stacked() || ev.button > 0 || ev.target.closest("button")) return;
  ev.preventDefault();
  const n = nodes.get(t.id), r = grid.getBoundingClientRect();
  const colW = (r.width + GAP) / COLS, rowH = ROW + GAP;
  const start = { px: ev.clientX, py: ev.clientY, x: t.x, y: t.y, w: t.w, h: t.h };
  n.classList.add("dragging");
  n.setPointerCapture(ev.pointerId);
  const move = (e2) => {
    const dc = Math.round((e2.clientX - start.px) / colW), dr = Math.round((e2.clientY - start.py) / rowH);
    if (mode === "move") { t.x = start.x + dc; t.y = start.y + dr; } else { t.w = start.w + dc; t.h = start.h + dr; }
    clampTile(t); place(n, t);
  };
  const up = () => {
    n.removeEventListener("pointermove", move); n.removeEventListener("pointerup", up); n.removeEventListener("pointercancel", up);
    n.classList.remove("dragging");
    if (t.x !== start.x || t.y !== start.y || t.w !== start.w || t.h !== start.h) { settle(t); relayout(); save(); }
  };
  n.addEventListener("pointermove", move); n.addEventListener("pointerup", up); n.addEventListener("pointercancel", up);
}

// -- saving ---------------------------------------------------------------------------------------
let saveTimer = null, saving = false, pending = false;
const state = $("#saveState");
function save() { state.textContent = "saving…"; clearTimeout(saveTimer); saveTimer = setTimeout(doSave, 400); }
async function doSave() {
  if (saving) { pending = true; return; }
  saving = true;
  const name = $("#benchName").value.trim();
  try {
    const r = await fetch("/dashboard/api/benches/" + encodeURIComponent(B.id), {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-CSRF-Token": B.csrf },
      body: JSON.stringify({ name: name || undefined, layout: { tiles } }),
    });
    const res = await r.json().catch(() => ({ ok: false, error: "HTTP " + r.status }));
    state.textContent = res.ok ? "saved" : "not saved: " + res.error;
    state.className = res.ok ? "mut" : "bad";
    if (res.ok && name) { $("#benchTitle").textContent = name; document.title = "benchlink – " + name; }
  } catch (err) { state.textContent = "not saved: " + err; state.className = "bad"; }
  saving = false;
  if (pending) { pending = false; doSave(); }
}

// -- edit mode, panel picker ----------------------------------------------------------------------
function setEditing(on) {
  editing = on;
  grid.classList.toggle("editing", on);
  $("#editBtn").textContent = on ? "Done" : "Edit layout";
  $("#editBtn").classList.toggle("primary", on);
  $("#addBtn").hidden = !on;
  $("#benchName").hidden = !on; $("#benchTitle").hidden = on;
}
$("#editBtn").addEventListener("click", () => setEditing(!editing));
$("#benchName").addEventListener("input", save);
const picker = $("#picker");
$("#addBtn").addEventListener("click", () => {
  const list = $("#pickerList"); list.textContent = "";
  for (const dev of devs.values()) {
    const opts = BLP.panelsFor(dev, "bench");
    const box = el("div", { class: "dev" }, el("b", {}, dev.id), dev.label ? el("span", { class: "mut" }, " " + dev.label) : null, dev.online ? null : el("span", { class: "mut" }, " · offline"));
    if (!opts.length) box.append(el("div", { class: "opts mut" }, dev.actions.length ? "no panels" : "has not connected yet"));
    // whole panels first, then single actions
    for (const [label, group] of [["Panels", opts.filter((p) => p.type !== "action")], ["Single actions", opts.filter((p) => p.type === "action")]]) {
      if (!group.length) continue;
      const row = el("div", { class: "opts" });
      for (const p of group) {
        const used = tiles.some((t) => t.device === dev.id && t.type === p.type && t.key === p.key);
        row.append(el("button", { type: "button", "data-add": dev.id + "|" + p.type + "|" + p.key, title: used ? "already on this bench (adding it again is possible)" : "", onclick: () => add(dev, p) }, (used ? "✓ " : "+ ") + p.title));
      }
      box.append(el("div", { class: "kind" }, label), row);
    }
    list.append(box);
  }
  if (!devs.size) list.append(el("p", { class: "mut" }, "No devices yet: add one on the Devices page."));
  picker.showModal();
});
$("#pickerClose").addEventListener("click", () => picker.close());
function add(dev, p) {
  if (tiles.length >= B.maxTiles) { picker.close(); state.textContent = "a bench holds at most " + B.maxTiles + " panels"; state.className = "bad"; return; }
  const [w, h] = SIZE[p.type] || [4, 6];
  const id = Math.random().toString(36).slice(2, 10);
  const t = { id, device: dev.id, type: p.type, key: p.key, x: 1, y: tiles.reduce((m, o) => Math.max(m, o.y + o.h), 1), w, h };
  tiles.push(t); settle(t);
  picker.close();
  const n = tileNode(t); nodes.set(id, n); grid.append(n);
  relayout(); showEmpty(); save();
  nodes.get(id).scrollIntoView({ block: "nearest", behavior: "smooth" });
}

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
