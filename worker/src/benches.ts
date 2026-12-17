// Benches: pages you arrange yourself from panels of several devices, like a lab bench (camera in
// the middle, the power supply's controls on one side, the scope's on the other). A bench is a
// named grid of tiles; each tile shows one panel (worker/src/panels.ts) of one device. Benches are
// shared by everyone who may use the dashboard, like the devices. Every control on a bench goes
// through /dashboard/api/call: the same queue, access levels, read-only mode and audit log.

import { base64url } from "./db";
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
