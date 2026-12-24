// The dashboard's JSON API (worker/src/app.ts). Every request carries the session cookie; changes
// carry the CSRF token from /dashboard/api/me. Errors come back as values, never as exceptions.

export interface Me { login: string; csrf: string; auth_mode: string }
export interface Alert { ts: string; name: string; level?: string; data?: unknown }
export interface Channel { name: string; unit?: string; label?: string }
export interface DeviceSummary {
  id: string;
  label: string;
  kind: string;
  model: string;
  vendor: string;
  online: boolean;
  last_seen: string | null;
  read_only: boolean;
  busy: boolean;
  queue_length: number;
  last_image_id: number | null;
  telemetry_latest: { t: string; values: Record<string, number | null> } | null;
  telemetry_channels: Channel[];
  last_alert: Alert | null;
  /** The phone or PC an instrument is plugged into; null for a device of its own. */
  gateway_id: string | null;
  /** It can switch something: only then it gets a STOP button (docs/DEVICE_MODEL.md section 5). */
  outputs: boolean;
  /** From the live socket only: changes when the device's actions or their access change. */
  manifest_rev?: string;
}
export interface AuditRow { id: number; ts: string; caller: string; device_id: string; tool: string; action: string; args: string; ok: boolean | number; error: string | null; duration_ms: number }
export interface EventRow { device_id: string; ts: string; name: string; level?: string; data: unknown }
export interface BenchSummary { id: string; name: string; panels: number; frames: number; updated_at: string; updated_by: string }
export interface CallResult { ok: boolean; error?: string; content?: ContentItem[]; duration_ms?: number; auth?: boolean; cancelled?: boolean }

export type Access = "normal" | "explicit" | "dashboard" | "none";
export interface JsonSchema { type?: string; properties?: Record<string, JsonSchema & { ui?: Record<string, unknown> }>; required?: string[]; enum?: unknown[]; minimum?: number; maximum?: number; default?: unknown; description?: string; ui?: Record<string, unknown> }
export interface ActionSpec { name: string; description: string; input_schema: JsonSchema; mutating: boolean; access?: Access; access_min?: Access; access_default?: Access; confirm?: boolean; check_action?: string; advanced?: boolean; category?: string; ui?: { group?: string; widget?: string; unit?: string; label?: string; order?: number } }
export interface Manifest { vendor: string; model: string; kind: string; description?: string; actions: ActionSpec[]; traits?: string[]; telemetry?: Channel[]; supports_scpi?: boolean; remote_screen?: { codec: string; width: number; height: number }; outputs?: false; local_url?: string }
export interface ContentItem { type: string; text?: string; data?: unknown; mime_type?: string; name?: string }
export interface DeviceDetail {
  device: { id: string; label: string; online: boolean; last_seen: string | null; connected_since: string | null; read_only: boolean; agent_version: string | null; gateway_id?: string | null };
  manifest: Manifest | null;
  /** The owner's setting per category where one is set for the whole category (camera, microphone, ...). */
  category_access?: Record<string, Access>;
  /** Raw SCPI for AI agents: part of an instrument's one choice. */
  scpi_access?: Access;
  telemetry_latest: { t: string; values: Record<string, number | null> } | null;
  last_alert: Alert | null;
  last_image_id: number | null;
  events: { ts: string; name: string; level?: string; data: unknown }[];
  audit: AuditRow[];
  keys: KeyRow[];
}
export interface KeyRow { id: string; device_id: string; key_prefix: string; created_at: string; created_by: string; revoked_at: string | null; last_used_at: string | null }
export interface NewKeyResult { ok: boolean; error?: string; device_id: string; label: string; key: string; hub_url: string }
/** A new pairing link (docs/DEVICE_MODEL.md section 1); its secret is in `link` after '#'. */
export interface PairingNew { ok: boolean; error?: string; id: string; link: string; code: string; expires_at: string; ttl_s: number }
export interface PairingStatus { id: string; state: "waiting" | "pairing" | "paired" | "expired" | "cancelled"; device_id: string | null; expires_at: string; now: string; code_ok?: boolean }
export interface HistoryEntry { id: number; ts: string; action: string; args: string; caller: string; kind: string; preview: string }
export interface TelemetryResult { from: string; to: string; channels: Record<string, { t_s?: number[]; v?: (number | null)[]; t0_s?: number; bucket_s?: number; v_mean?: (number | null)[]; v_min?: (number | null)[]; v_max?: (number | null)[] }>; latest?: { t: string; values: Record<string, number | null> } | null }

export interface BenchDetail {
  bench: { id: string; name: string; created_at: string; created_by: string; updated_at: string; updated_by: string };
  layout: { tiles: import("./benchLayout").Tile[]; frames: import("./benchLayout").Frame[] };
  devices: { id: string; label: string; online: boolean; read_only: boolean; actions: ActionSpec[]; traits: string[]; telemetry: Channel[]; telemetry_latest: unknown; last_alert: unknown; last_image_id: number | null }[];
  limits: { columns: number; max_tiles: number; max_tile_rows: number; max_rows: number; max_frames: number };
}

export class NotLoggedIn extends Error { constructor() { super("Your sign-in has expired."); } }
/** An answer other than 2xx; status 404: the device or bench does not exist (any more). */
export class HttpError extends Error { constructor(readonly status: number, message: string) { super(message); } }

// -- sign-in: a 401 from any request (the session lasts 12 h) shows one notice to sign in again --
let signedOut = false;
const outListeners = new Set<() => void>();
function setSignedOut() {
  if (signedOut) return;
  signedOut = true;
  for (const l of outListeners) l();
}
/** Calls fn once the sign-in has expired; returns the unsubscribe. */
export function onSignedOut(fn: () => void): () => void { outListeners.add(fn); if (signedOut) fn(); return () => { outListeners.delete(fn); }; }
/** The login that leads back to this page. */
export const loginUrl = () => {
  const l = (globalThis as { location?: { pathname: string; search: string } }).location;
  return "/login?next=" + encodeURIComponent(l ? l.pathname + l.search : "/app/devices");
};

// -- connection: whether the last request reached benchlink (the app shows a notice when not) --
let reachable = true;
const connListeners = new Set<(ok: boolean) => void>();
function setReachable(ok: boolean) {
  if (ok === reachable) return;
  reachable = ok;
  for (const l of connListeners) l(ok);
}
/** Calls fn(ok) whenever benchlink becomes reachable or unreachable; returns the unsubscribe. */
export function onConnection(fn: (ok: boolean) => void): () => void { connListeners.add(fn); return () => { connListeners.delete(fn); }; }
/** fetch that records whether benchlink answered (any HTTP answer counts; no answer does not). */
async function tracked(input: string, init?: RequestInit): Promise<Response> {
  try {
    const r = await fetch(input, init);
    setReachable(true);
    return r;
  } catch (err) {
    setReachable(false);
    throw err;
  }
}

async function get<T>(path: string): Promise<T> {
  const r = await tracked(path, { headers: { Accept: "application/json" } });
  if (r.status === 401) { setSignedOut(); throw new NotLoggedIn(); }
  if (!r.ok) throw new HttpError(r.status, r.status === 404 ? "not found" : `benchlink answered with an error (HTTP ${r.status}). Try again in a moment.`);
  return (await r.json()) as T;
}

let csrf = "";
async function post<T>(path: string, body: unknown): Promise<T | CallResult> {
  try {
    const r = await tracked(path, { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf }, body: JSON.stringify(body) });
    if (r.status === 401) { setSignedOut(); return { ok: false, auth: true, error: "Your sign-in has expired: sign in again." }; }
    return (await r.json()) as T;
  } catch (err) {
    // the request may have arrived although its answer did not: never claim that nothing happened
    return { ok: false, error: "No answer from benchlink (connection lost?): it may or may not have been carried out. Check the device's state or Activity before trying again." };
  }
}

export const api = {
  async me(): Promise<Me> { const m = await get<Me>("/dashboard/api/me"); csrf = m.csrf; return m; },
  devices: () => get<DeviceSummary[]>("/dashboard/api/devices"),
  /** One device's card data (state, newest values, alert): the device page polls it. */
  deviceSummary: (id: string) => get<DeviceSummary[]>("/dashboard/api/devices?id=" + encodeURIComponent(id)).then((x) => x[0] ?? null),
  activity: (q: { device?: string; caller?: string; errors?: boolean; source?: string; limit?: number }) => {
    const p = new URLSearchParams();
    if (q.source) p.set("source", q.source);
    if (q.device) p.set("device", q.device);
    if (q.caller) p.set("caller", q.caller);
    if (q.errors) p.set("errors", "1");
    p.set("limit", String(q.limit ?? 100));
    return get<{ audit: AuditRow[]; events: EventRow[] }>("/dashboard/api/activity?" + p);
  },
  device: (id: string) => get<DeviceDetail>("/dashboard/api/device/" + encodeURIComponent(id)),
  history: (id: string) => get<HistoryEntry[]>("/dashboard/api/history/" + encodeURIComponent(id)),
  historyItem: (id: string, hid: number) => get<HistoryEntry & { content: ContentItem[] }>("/dashboard/api/history/" + encodeURIComponent(id) + "/" + hid),
  telemetry: (id: string, minutes: number, maxPoints: number, sinceMs?: number) =>
    get<TelemetryResult>("/dashboard/api/telemetry/" + encodeURIComponent(id) + "?minutes=" + minutes + "&max_points=" + maxPoints + (sinceMs ? "&since_ms=" + sinceMs : "")),
  /** Runs an action like the AI agents' calls: same queue, access levels, read-only mode and audit log. */
  call: (device: string, action: string, args: Record<string, unknown>, opts: { history?: boolean; confirmed?: boolean; timeoutMs?: number } = {}) =>
    post<CallResult>("/dashboard/api/call", { device_id: device, action, args, history: opts.history !== false, confirmed: opts.confirmed === true, ...(opts.timeoutMs ? { timeout_ms: opts.timeoutMs } : {}) }) as Promise<CallResult>,
  setAccess: (device: string, action: string, access: Access | null) =>
    post<{ ok: boolean; error?: string; access?: Access }>("/dashboard/api/device/" + encodeURIComponent(device) + "/access", { action, access }),
  setCategoryAccess: (device: string, category: string, access: Access | null) =>
    post<{ ok: boolean; error?: string; access?: Access | null }>("/dashboard/api/device/" + encodeURIComponent(device) + "/access", { category, access }),
  csrf: () => csrf,
  /** Adds a device and creates its first key (the key is in this answer only). */
  addDevice: (device_id: string, label: string) => post<NewKeyResult>("/dashboard/api/devices", { device_id, label }),
  /** A pairing link for a device with the benchlink app; the dashboard watches it until it pairs. */
  createPairing: () => post<PairingNew>("/dashboard/api/pairings", {}),
  pairing: (id: string) => get<PairingStatus>("/dashboard/api/pairings/" + encodeURIComponent(id)),
  cancelPairing: (id: string) => post<{ ok: boolean; error?: string }>("/dashboard/api/pairings/" + encodeURIComponent(id) + "/cancel", {}),
  newKey: (device: string) => post<NewKeyResult>("/dashboard/api/device/" + encodeURIComponent(device) + "/keys", {}),
  revokeKey: (keyId: string) => post<{ ok: boolean; error?: string; disconnected?: boolean }>("/dashboard/api/keys/" + encodeURIComponent(keyId) + "/revoke", {}),
  ackAlerts: (device: string) => post<{ ok: boolean; error?: string }>("/dashboard/api/device/" + encodeURIComponent(device) + "/alerts/ack", {}),
  setLabel: (device: string, label: string) => post<{ ok: boolean; error?: string; label?: string }>("/dashboard/api/device/" + encodeURIComponent(device) + "/label", { label }),
  setReadOnly: (device: string, read_only: boolean) => post<{ ok: boolean; error?: string }>("/dashboard/api/device/" + encodeURIComponent(device) + "/readonly", { read_only }),
  deleteDevice: (device: string) => post<{ ok: boolean; error?: string }>("/dashboard/api/device/" + encodeURIComponent(device) + "/delete", {}),
  benches: () => get<BenchSummary[]>("/dashboard/api/benches"),
  bench: (id: string) => get<BenchDetail>("/dashboard/api/benches/" + encodeURIComponent(id)),
  saveBench: (id: string, body: { name?: string; layout?: unknown }) => post<{ ok: boolean; error?: string }>("/dashboard/api/benches/" + encodeURIComponent(id), body),
  deleteBench: (id: string) => post<{ ok: boolean; error?: string }>("/dashboard/api/benches/" + encodeURIComponent(id) + "/delete", {}),
  createBench: (name: string) => post<{ ok: boolean; id?: string; error?: string }>("/dashboard/api/benches", { name }),
  /** Emergency stop of one device or "all". */
  estop: (target: string) => post<{ ok: boolean; results?: Record<string, CallResult>; error?: string }>("/dashboard/api/estop", { device_id: target }),
};

export const imageUrl = (device: string, hid: number) => `/dashboard/history/${encodeURIComponent(device)}/${hid}/image`;
