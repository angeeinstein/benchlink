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
export interface CallResult { ok: boolean; error?: string; content?: unknown[]; duration_ms?: number; auth?: boolean }

export class NotLoggedIn extends Error {}

async function get<T>(path: string): Promise<T> {
  const r = await fetch(path, { headers: { Accept: "application/json" } });
  if (r.status === 401) throw new NotLoggedIn();
  if (!r.ok) throw new Error(`${path}: HTTP ${r.status}`);
  return (await r.json()) as T;
}

let csrf = "";
async function post<T>(path: string, body: unknown): Promise<T | CallResult> {
  try {
    const r = await fetch(path, { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf }, body: JSON.stringify(body) });
    if (r.status === 401) return { ok: false, auth: true, error: "not logged in: reload the page" };
    return (await r.json()) as T;
  } catch (err) {
    return { ok: false, error: "network error: " + String(err) };
  }
}

export const api = {
  async me(): Promise<Me> { const m = await get<Me>("/dashboard/api/me"); csrf = m.csrf; return m; },
  devices: () => get<DeviceSummary[]>("/dashboard/api/devices"),
  activity: (q: { device?: string; caller?: string; errors?: boolean; limit?: number }) => {
    const p = new URLSearchParams();
    if (q.device) p.set("device", q.device);
    if (q.caller) p.set("caller", q.caller);
    if (q.errors) p.set("errors", "1");
    p.set("limit", String(q.limit ?? 100));
    return get<{ audit: AuditRow[]; events: EventRow[] }>("/dashboard/api/activity?" + p);
  },
  benches: () => get<BenchSummary[]>("/dashboard/api/benches"),
  createBench: (name: string) => post<{ ok: boolean; id?: string; error?: string }>("/dashboard/api/benches", { name }),
  /** Emergency stop of one device or "all". */
  estop: (target: string) => post<{ ok: boolean; results?: Record<string, CallResult>; error?: string }>("/dashboard/api/estop", { device_id: target }),
};

export const imageUrl = (device: string, hid: number) => `/dashboard/history/${encodeURIComponent(device)}/${hid}/image`;
