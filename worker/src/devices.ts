// Operations on devices shared by the MCP tools and the dashboard.

import type { PanelDevice } from "./benches";
import * as db from "./db";
import type { Env } from "./env";
import type { CallInput, DeviceStatus, HistoryEntry, StoredEvent } from "./hub";
import { agentMayRead, agentMayReadEvent, type Access, type EventLevel, type TelemetryResult } from "./protocol";
import type { ContentItem } from "./protocol";
import type { DeviceResult } from "./protocol";

/** The DeviceHub RPC surface (typed by hand: the generated RPC types are too deep for tsc). */
export interface HubApi {
  fetch(request: Request): Promise<Response>;
  status(deviceId: string): Promise<DeviceStatus>;
  events(limit?: number, level?: EventLevel): Promise<StoredEvent[]>;
  telemetry(opts: { fromMs: number; toMs: number; maxPoints?: number; channels?: string[] }): Promise<TelemetryResult>;
  telemetryCsvInfo(opts: { fromMs: number; toMs: number }): Promise<{ channels: string[]; samples: number }>;
  telemetryCsvPage(opts: { fromMs: number; toMs: number; channels: string[]; afterK: number; skip: number; rows?: number }): Promise<{ csv: string; nextK: number | null; skip: number }>;
  call(input: CallInput): Promise<DeviceResult>;
  disconnect(keyId: string | null, code?: number, reason?: string): Promise<number>;
  reset(): Promise<void>;
  setReadOnly(readOnly: boolean): Promise<void>;
  acknowledgeAlerts(): Promise<void>;
  setAccess(deviceId: string, action: string, access: Access | null, caller: string): Promise<{ ok: boolean; error?: string; access?: Access }>;
  setCategoryAccess(deviceId: string, category: string, access: Access | null, caller: string): Promise<{ ok: boolean; error?: string; access?: Access | null }>;
  categoryAccess(): Promise<Record<string, Access>>;
  history(limit?: number): Promise<HistoryEntry[]>;
  historyItem(id: number): Promise<(HistoryEntry & { content: ContentItem[] }) | null>;
  historyImage(id: number): Promise<{ mime_type: string; data: string } | null>;
}

export function hub(env: Env, deviceId: string): HubApi {
  return env.DEVICE_HUB.get(env.DEVICE_HUB.idFromName(deviceId)) as unknown as HubApi;
}

export interface DeviceSummary {
  id: string;
  label: string;
  kind: string;
  model: string;
  vendor: string;
  online: boolean;
  last_seen: string | null;
  read_only: boolean;
  agent_version: string | null;
  busy: boolean;
  queue_length: number;
  last_image_id: number | null;
  telemetry_latest: DeviceStatus["telemetry_latest"];
  /** Declared telemetry channels (name, unit, label) from the manifest. */
  telemetry_channels: { name: string; unit?: string; label?: string }[];
  last_alert: DeviceStatus["last_alert"];
  /** The device it is reached through (a phone or PC agent that added it), null for one of its own. */
  gateway_id: string | null;
  /** It can switch something, so it gets a STOP button; false only where the manifest says so. */
  outputs: boolean;
}

/**
 * All devices, or only `onlyId` (an empty list if it does not exist). `forAgents`: without the values
 * and alerts the owner does not let AI agents read.
 */
export async function listDeviceSummaries(env: Env, onlyId?: string, forAgents = false): Promise<DeviceSummary[]> {
  const rows = (await db.listDevices(env.DB)).filter((r) => !onlyId || r.id === onlyId);
  const statuses = await Promise.all(
    rows.map((r) =>
      hub(env, r.id)
        .status(r.id)
        .catch((): DeviceStatus | null => null),
    ),
  );
  return rows.map((r, i) => {
    const s = statuses[i];
    const hide = forAgents && s ? s.category_access : {};
    const latest = s?.telemetry_latest ?? null;
    const values = Object.fromEntries(Object.entries(latest?.values ?? {}).filter(([n]) => agentMayRead(s?.manifest ?? null, hide, n)));
    return {
      id: r.id,
      label: r.label,
      kind: s?.manifest?.kind || r.kind,
      model: s?.manifest?.model || r.model,
      vendor: s?.manifest?.vendor || "",
      online: s?.online ?? false,
      last_seen: s?.last_seen ?? null,
      read_only: !!r.read_only,
      agent_version: s?.agent_version ?? null,
      busy: s?.busy ?? false,
      queue_length: s?.queue_length ?? 0,
      last_image_id: s?.last_image_id ?? null,
      telemetry_latest: latest && Object.keys(values).length ? { ...latest, values } : null,
      telemetry_channels: s?.manifest?.telemetry ?? [],
      last_alert: s?.last_alert && agentMayReadEvent(s.manifest, hide, s.last_alert.name) ? s.last_alert : null,
      gateway_id: r.gateway_id ?? null,
      outputs: s?.manifest?.outputs !== false,
    };
  });
}

/** Every device with what the dashboard panels need: the effective manifest (owner's access
 *  settings applied), state, newest telemetry and alert. For the bench page. */
export async function listPanelDevices(env: Env): Promise<PanelDevice[]> {
  const rows = await db.listDevices(env.DB);
  const statuses = await Promise.all(rows.map((r) => hub(env, r.id).status(r.id).catch((): DeviceStatus | null => null)));
  return rows.map((r, i) => {
    const s = statuses[i];
    return {
      id: r.id,
      label: r.label,
      online: s?.online ?? false,
      read_only: !!r.read_only,
      actions: s?.manifest?.actions ?? [],
      traits: s?.manifest?.traits ?? [],
      telemetry: s?.manifest?.telemetry ?? [],
      telemetry_latest: s?.telemetry_latest ?? null,
      last_alert: s?.last_alert ?? null,
      last_image_id: s?.last_image_id ?? null,
    };
  });
}

export async function emergencyStop(env: Env, target: string, caller: string, tool: string, client: string | null = null): Promise<Record<string, DeviceResult>> {
  const ids = target === "all" ? (await db.listDevices(env.DB)).map((d) => d.id) : [target];
  const results = await Promise.all(
    ids.map((id) =>
      hub(env, id)
        .call({ deviceId: id, action: "emergency_stop", caller, client, tool, source: tool === "dashboard" ? "dashboard" : "mcp" })
        .catch((e: unknown): DeviceResult => ({ ok: false, content: [], error: String(e), duration_ms: 0 })),
    ),
  );
  return Object.fromEntries(ids.map((id, i) => [id, results[i]]));
}
