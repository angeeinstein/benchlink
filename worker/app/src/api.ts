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
}
export interface AuditRow { id: number; ts: string; caller: string; device_id: string; tool: string; action: string; args: string; ok: boolean | number; error: string | null; duration_ms: number }
export interface EventRow { device_id: string; ts: string; name: string; level?: string; data: unknown }
export interface BenchSummary { id: string; name: string; panels: number; frames: number; updated_at: string; updated_by: string }
export interface CallResult { ok: boolean; error?: string; content?: ContentItem[]; duration_ms?: number; auth?: boolean; cancelled?: boolean }

export type Access = "normal" | "explicit" | "dashboard" | "none";
export interface JsonSchema { type?: string; properties?: Record<string, JsonSchema & { ui?: Record<string, unknown> }>; required?: string[]; enum?: unknown[]; minimum?: number; maximum?: number; default?: unknown; description?: string; ui?: Record<string, unknown> }
export interface ActionSpec { name: string; description: string; input_schema: JsonSchema; mutating: boolean; access?: Access; access_min?: Access; access_default?: Access; confirm?: boolean; ui?: { group?: string; widget?: string; unit?: string; label?: string; order?: number } }
export interface Manifest { vendor: string; model: string; kind: string; description?: string; actions: ActionSpec[]; traits?: string[]; telemetry?: Channel[]; supports_scpi?: boolean; remote_screen?: { codec: string; width: number; height: number } }
export interface ContentItem { type: string; text?: string; data?: unknown; mime_type?: string }
export interface DeviceDetail {
  device: { id: string; label: string; online: boolean; last_seen: string | null; connected_since: string | null; read_only: boolean; agent_version: string | null };
  manifest: Manifest | null;
  telemetry_latest: { t: string; values: Record<string, number | null> } | null;
  last_alert: Alert | null;
  last_image_id: number | null;
  events: { ts: string; name: string; level?: string; data: unknown }[];
  audit: AuditRow[];
  keys: KeyRow[];
}
export interface KeyRow { id: string; device_id: string; key_prefix: string; created_at: string; created_by: string; revoked_at: string | null; last_used_at: string | null }
export interface NewKeyResult { ok: boolean; error?: string; device_id: string; label: string; key: string; hub_url: string }
export interface HistoryEntry { id: number; ts: string; action: string; args: string; caller: string; kind: string; preview: string }
export interface TelemetryResult { from: string; to: string; channels: Record<string, { t_s?: number[]; v?: (number | null)[]; t0_s?: number; bucket_s?: number; v_mean?: (number | null)[]; v_min?: (number | null)[]; v_max?: (number | null)[] }>; latest?: { t: string; values: Record<string, number | null> } | null }

export interface BenchDetail {
  bench: { id: string; name: string; created_at: string; created_by: string; updated_at: string; updated_by: string };
  layout: { tiles: import("./benchLayout").Tile[]; frames: import("./benchLayout").Frame[] };
  devices: { id: string; label: string; online: boolean; read_only: boolean; actions: ActionSpec[]; traits: string[]; telemetry: Channel[]; telemetry_latest: unknown; last_alert: unknown; last_image_id: number | null }[];
  limits: { columns: number; max_tiles: number; max_tile_rows: number; max_rows: number; max_frames: number };
}

export class NotLoggedIn extends Error {}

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
  if (r.status === 401) throw new NotLoggedIn();
  if (!r.ok) throw new Error(`${path}: HTTP ${r.status}`);
  return (await r.json()) as T;
}

let csrf = "";
async function post<T>(path: string, body: unknown): Promise<T | CallResult> {
  try {
    const r = await tracked(path, { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf }, body: JSON.stringify(body) });
    if (r.status === 401) return { ok: false, auth: true, error: "not logged in: reload the page" };
    return (await r.json()) as T;
  } catch (err) {
    return { ok: false, error: "network error: " + String(err) };
  }
}

export const api = {
  async me(): Promise<Me> { const m = await get<Me>("/dashboard/api/me"); csrf = m.csrf; return m; },
  devices: () => get<DeviceSummary[]>("/dashboard/api/devices"),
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
  /** Runs an action like Claude's calls: same queue, access levels, read-only mode and audit log. */
  call: (device: string, action: string, args: Record<string, unknown>, opts: { history?: boolean; confirmed?: boolean; timeoutMs?: number } = {}) =>
    post<CallResult>("/dashboard/api/call", { device_id: device, action, args, history: opts.history !== false, confirmed: opts.confirmed === true, ...(opts.timeoutMs ? { timeout_ms: opts.timeoutMs } : {}) }) as Promise<CallResult>,
  setAccess: (device: string, action: string, access: Access | null) =>
    post<{ ok: boolean; error?: string; access?: Access }>("/dashboard/api/device/" + encodeURIComponent(device) + "/access", { action, access }),
  csrf: () => csrf,
  /** Adds a device and creates its first key (the key is in this answer only). */
  addDevice: (device_id: string, label: string) => post<NewKeyResult>("/dashboard/api/devices", { device_id, label }),
  newKey: (device: string) => post<NewKeyResult>("/dashboard/api/device/" + encodeURIComponent(device) + "/keys", {}),
  revokeKey: (keyId: string) => post<{ ok: boolean; error?: string; disconnected?: boolean }>("/dashboard/api/keys/" + encodeURIComponent(keyId) + "/revoke", {}),
  ackAlerts: (device: string) => post<{ ok: boolean; error?: string }>("/dashboard/api/device/" + encodeURIComponent(device) + "/alerts/ack", {}),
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
