// DeviceHub: one Durable Object per device. Holds the device's WebSocket (hibernation API),
// stores its manifest and last_seen, queues requests (one at a time, lane.ts) and matches responses.

import { activeAlert, parseClears } from "./alerts";
import { telemetryCsvRows } from "./csv";
import { DurableObject } from "cloudflare:workers";
import * as db from "./db";
import type { Env } from "./env";
import {
  CHUNK_BYTES,
  CLOSE,
  ChunkAssembler,
  type ContentItem,
  DEFAULT_TIMEOUT_MS,
  type DeviceResult,
  ESTOP_TIMEOUT_MS,
  HELLO_TIMEOUT_MS,
  MAX_EVENTS,
  MAX_EVENT_BYTES,
  MAX_FRAME_BYTES,
  MAX_TIMEOUT_MS,
  type JsonValue,
  type Manifest,
  OFFLINE_AFTER_S,
  PING_FRAME,
  PING_INTERVAL_S,
  PONG_FRAME,
  PROTOCOL_VERSION,
  ProtocolError,
  SCREEN_MAX_SESSION_MS,
  parseScreenFrame,
  screenInput,
  MAX_CONCURRENT,
  QUEUE_WAIT_MS,
  isQuery,
  normalizeContent,
  parseFrame,
  summarizeArgs,
  validateArgs,
  validateManifest,
  validateScpiCommand,
  type CallSource,
  type RequestBy,
  requestBy,
  type EventLevel,
  type TelemetryResult,
  type TelemetrySample,
  accessError,
  withUses,
  accessFloor,
  effectiveAction,
  accessOverrideError,
  manifestWithOverrides,
  categoryOverrides,
  hasCategory,
  REST,
  textHash,
  scpiAccessError,
  ACCESS_LEVELS,
  withAccessOverride,
  type Access,
  normalizeLevel,
  parseTelemetry,
  TelemetryAggregator,
} from "./protocol";
import { Lane } from "./lane";

const ALARM_INTERVAL_MS = 15_000;
// Measurement history: successful results of reading actions, newest kept.
export const HISTORY_MAX_ENTRIES = 100;
const HISTORY_MAX_ENTRY_BYTES = 2 * 1024 * 1024;
// Telemetry: samples are buffered and written as one row per interval (rows written are what
// costs on Cloudflare, see docs/PROTOCOL.md section 3.10); full resolution is kept for the
// retention time.
const TELEMETRY_DEFAULT_INTERVAL_S = 5;
const TELEMETRY_DEFAULT_RETENTION_H = 24;
const TELEMETRY_MAX_BUFFER = 600;
const TELEMETRY_PRUNE_EVERY_MS = 10 * 60_000;
// Live values (PROTOCOL.md section 3.12): while a dashboard page watches, a device that offers it
// samples every LIVE_PERIOD_S and sends each sample at once. The hub renews the request with every
// alarm; a device falls back to its normal rate LIVE_LEASE_S after the last renewal.
const LIVE_PERIOD_S = 0.25;
const LIVE_LEASE_S = 60;
const LIVE_MAX_SOCKETS = 20;
// close code for the page that gives way: it polls for a minute before it tries again (panels.ts LIVE_FULL)
const LIVE_FULL_CLOSE = 4000;

interface Attachment {
  deviceId: string;
  keyId: string | null; // set by the Worker for header auth, or after a hello with key
  welcomed: boolean;
  connectedAt: number;
  lastRx: number;
  agentVersion?: string;
  /** Set on a dashboard viewer's socket (remote screen, PROTOCOL.md section 3.11), not a device's. */
  viewer?: { login: string; sid: number; openedAt: number };
  /** Set on a dashboard page's live-values socket (PROTOCOL.md section 3.12), not a device's. */
  /** values: it shows the device's telemetry, so it gets each sample (and the device sends them faster). */
  live?: { login: string; openedAt: number; values: boolean };
  /** The device's hello listed "telemetry_live": it can sample faster while someone watches. */
  liveOk?: boolean;
}

/** Why the caller may not run the action as the owner's settings are now, or null. */
type Denied = (spec: Manifest["actions"][number], m: Manifest) => string | null;

interface Pending {
  id: string;
  action: string;
  ws: WebSocket;
  timer: ReturnType<typeof setTimeout>;
  resolve: (r: Omit<DeviceResult, "duration_ms">) => void;
  assembler?: ChunkAssembler;
  head?: { ok: boolean; error?: string };
  /** A reading action: sent once more if a new connection of the device replaces the one it went to. */
  again?: { args: Record<string, unknown>; by?: RequestBy; deadline: number; denied: Denied };
}

export interface CallInput {
  deviceId: string;
  action: string;
  args?: Record<string, unknown>;
  timeoutMs?: number;
  caller: string;
  tool: string;
  /** Who is asking: Claude/other MCP clients or a person in the dashboard (access levels). */
  source: CallSource;
  /** The caller explicitly confirmed an action with access "explicit". */
  confirmed?: boolean;
  /** The MCP client's name (as it registered, e.g. "Claude"), when known. */
  client?: string | null;
  /** Do not keep the result in the measurement history (e.g. auto-refreshed dashboard screenshots). */
  noHistory?: boolean;
}

export interface DeviceStatus {
  device_id: string;
  online: boolean;
  last_seen: string | null;
  connected_since: string | null;
  agent_version: string | null;
  manifest: Manifest | null;
  queue_length: number;
  busy: boolean;
  last_image_id: number | null;
  /** Newest telemetry sample, if the device sends telemetry. */
  telemetry_latest: { t: string; values: Record<string, number | null> } | null;
  /** Newest warning or alarm event. */
  last_alert: StoredEvent | null;
  /** The owner's choice for raw SCPI (part of the instrument's one choice), "normal" without one. */
  scpi_access: Access;
  /** The owner's choices for AI agents, per category. */
  category_access: Record<string, Access>;
}

export interface HistoryEntry {
  id: number;
  ts: string;
  action: string;
  args: string;
  caller: string;
  kind: "image" | "audio" | "waveform" | "json" | "text";
  size: number;
  preview: string;
}

export interface StoredEvent {
  ts: string;
  name: string;
  data: JsonValue;
  /** Missing in events stored before levels existed: treat as "info". */
  level?: EventLevel;
  /** Earlier events this one resolves (src/alerts.ts). */
  clears?: string[];
}

function fail(error: string): Omit<DeviceResult, "duration_ms"> {
  return { ok: false, content: [], error };
}

function randomId(): string {
  const b = new Uint8Array(8);
  crypto.getRandomValues(b);
  return "r-" + [...b].map((x) => x.toString(16).padStart(2, "0")).join("");
}

export class DeviceHub extends DurableObject<Env> {
  private pending = new Map<string, Pending>();
  private readonly queue = new Lane<Omit<DeviceResult, "duration_ms">>(1, QUEUE_WAIT_MS, fail);
  /** Actions that the device runs beside another one (manifest: concurrent). */
  private readonly beside = new Lane<Omit<DeviceResult, "duration_ms">>(MAX_CONCURRENT, QUEUE_WAIT_MS, fail);
  // Telemetry not yet written (lost if the object is evicted: at most one interval).
  private telemetryBuf: TelemetrySample[] = [];
  private telemetryLastFlush = 0;
  private telemetryLastPrune = 0;
  private telemetryLatest: TelemetrySample | null = null;

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    // Answered by the runtime without waking the object (PROTOCOL.md section 3.8).
    ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair(PING_FRAME, PONG_FRAME));
  }

  // -- WebSocket lifecycle ------------------------------------------------------------------

  /** Called by the Worker with an already authorized (header key) or not yet authorized upgrade. */
  async fetch(request: Request): Promise<Response> {
    if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
      return new Response("expected a WebSocket upgrade", { status: 426 });
    }
    const deviceId = request.headers.get("X-Benchlink-Device") ?? "";
    const viewerLogin = request.headers.get("X-Benchlink-Viewer");
    if (viewerLogin) return this.screenOp(() => this.openViewer(deviceId, viewerLogin));
    const liveLogin = request.headers.get("X-Benchlink-Live");
    if (liveLogin) return this.openLive(deviceId, liveLogin, request.headers.get("X-Benchlink-Live-Values") !== "0");
    const keyId = request.headers.get("X-Benchlink-Key-Id") || null;
    const pair = new WebSocketPair();
    const [client, server] = [pair[0], pair[1]];
    this.ctx.acceptWebSocket(server, [deviceId]);
    const now = Date.now();
    const att: Attachment = { deviceId, keyId, welcomed: false, connectedAt: now, lastRx: now };
    server.serializeAttachment(att);
    await this.ctx.storage.put("device_id", deviceId);
    await this.scheduleAlarm(now + HELLO_TIMEOUT_MS);
    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(ws: WebSocket, message: string | ArrayBuffer): Promise<void> {
    const att = ws.deserializeAttachment() as Attachment;
    if (att.viewer) {
      await this.handleViewerMessage(ws, att, message);
      return;
    }
    if (att.live) {
      this.handleLiveMessage(ws, att, message);
      return;
    }
    if (typeof message !== "string") {
      // binary frames carry remote-screen data, only from a welcomed device that offers it
      if (!att.welcomed || !(await this.remoteScreen())) {
        this.closeWith(ws, CLOSE.PROTOCOL, "binary frames are only used for the remote screen", "bad_message");
        return;
      }
      if (message.byteLength > MAX_FRAME_BYTES) {
        this.closeWith(ws, CLOSE.TOO_LARGE, `frame larger than ${MAX_FRAME_BYTES} bytes`, "too_large");
        return;
      }
      att.lastRx = Date.now();
      ws.serializeAttachment(att);
      this.forwardScreenData(ws, message);
      return;
    }
    if (message.length > MAX_FRAME_BYTES) {
      this.closeWith(ws, CLOSE.TOO_LARGE, `frame larger than ${MAX_FRAME_BYTES} bytes`, "too_large");
      return;
    }
    att.lastRx = Date.now();
    ws.serializeAttachment(att);

    let msg: Record<string, unknown> & { type: string };
    try {
      msg = parseFrame(message);
    } catch (e) {
      const err = e as ProtocolError;
      if (!att.welcomed) this.closeWith(ws, CLOSE.PROTOCOL, err.message, err.code);
      else this.sendJson(ws, { type: "error", code: err.code, message: err.message });
      return;
    }

    if (!att.welcomed) {
      if (msg.type !== "hello") {
        this.closeWith(ws, CLOSE.PROTOCOL, "the first message must be hello", "bad_message");
        return;
      }
      await this.handleHello(ws, att, msg);
      return;
    }

    try {
      switch (msg.type) {
        case "response":
          this.handleResponse(ws, msg);
          break;
        case "chunk":
          this.handleChunk(ws, msg);
          break;
        case "event":
          await this.handleEvent(msg);
          break;
        case "manifest":
          await this.handleManifest(ws, att, msg);
          break;
        case "telemetry":
          this.handleTelemetry(msg);
          break;
        case "ping":
          ws.send(PONG_FRAME);
          break;
        case "pong":
          break;
        case "screen_info":
        case "screen_closed":
          this.handleScreenMessage(ws, msg);
          break;
        case "error":
          console.log(`device ${att.deviceId} reported error: ${String(msg.code)}: ${String(msg.message)}`);
          break;
        case "hello":
          this.sendJson(ws, { type: "error", code: "bad_message", message: "already welcomed" });
          break;
        default:
          this.sendJson(ws, { type: "error", code: "unknown_type", message: `unknown message type '${msg.type}'` });
      }
    } catch (e) {
      const err = e instanceof ProtocolError ? e : new ProtocolError("bad_message", String(e));
      this.sendJson(ws, { type: "error", code: err.code, message: err.message, id: typeof msg.id === "string" ? msg.id : undefined });
    }
  }

  async webSocketClose(ws: WebSocket, code: number, reason: string): Promise<void> {
    if ((ws.deserializeAttachment() as Attachment | null)?.live) {
      this.liveGone(ws);
      return;
    }
    if ((ws.deserializeAttachment() as Attachment | null)?.viewer) {
      await this.viewerGone(ws, "closed by the viewer");
      try {
        ws.close(1000, "bye");
      } catch {
        /* already closed */
      }
      return;
    }
    await this.onGone(ws, `device disconnected (${code}${reason ? " " + reason : ""})`);
    try {
      ws.close(code === 1005 || code === 1006 ? 1000 : code, "bye");
    } catch {
      /* already closed */
    }
  }

  async webSocketError(ws: WebSocket): Promise<void> {
    if ((ws.deserializeAttachment() as Attachment | null)?.live) {
      this.liveGone(ws);
      return;
    }
    if ((ws.deserializeAttachment() as Attachment | null)?.viewer) {
      await this.viewerGone(ws, "viewer connection error");
      return;
    }
    await this.onGone(ws, "device connection error");
  }

  async alarm(): Promise<void> {
    const now = Date.now();
    this.flushTelemetry(now, true);
    let live = 0;
    for (const ws of this.ctx.getWebSockets()) {
      const att = ws.deserializeAttachment() as Attachment | null;
      if (!att) continue;
      // a page that watches needs no alarm of its own: with the device offline the object can sleep, and a
      // connected device keeps the alarm going (its live rate is renewed below)
      if (att.live) continue;
      if (att.viewer) {
        if (now - att.viewer.openedAt > SCREEN_MAX_SESSION_MS) {
          this.sendJson(ws, { type: "closed", reason: `sessions end after ${SCREEN_MAX_SESSION_MS / 60_000} min: open it again to continue` });
          await this.viewerGone(ws, "time limit");
          this.closeWith(ws, 1000, "time limit");
        } else live++;
        continue;
      }
      if (!att.welcomed) {
        if (now - att.connectedAt > HELLO_TIMEOUT_MS) {
          this.closeWith(ws, CLOSE.TIMEOUT, "no hello received in time", "bad_message");
          await this.onGone(ws, "no hello");
          continue;
        }
      } else if (now - this.lastTraffic(ws, att) > OFFLINE_AFTER_S * 1000) {
        this.closeWith(ws, CLOSE.TIMEOUT, `no traffic for ${OFFLINE_AFTER_S} s`);
        await this.onGone(ws, "device timed out");
        continue;
      }
      live++;
    }
    this.renewLive(); // a page still watches: the device keeps its live rate
    if (live > 0) await this.ctx.storage.setAlarm(now + ALARM_INTERVAL_MS);
  }

  // -- protocol handlers --------------------------------------------------------------------

  private async handleHello(ws: WebSocket, att: Attachment, msg: Record<string, unknown>): Promise<void> {
    if (msg.protocol !== PROTOCOL_VERSION) {
      this.closeWith(ws, CLOSE.PROTOCOL, `unsupported protocol ${String(msg.protocol)}, hub speaks ${PROTOCOL_VERSION}`, "protocol_version");
      return;
    }
    if (msg.device_id !== att.deviceId) {
      this.closeWith(ws, CLOSE.UNAUTHORIZED, "device_id does not match the key or URL", "unauthorized");
      return;
    }
    if (!att.keyId) {
      const found = typeof msg.key === "string" ? await db.lookupKey(this.env.DB, msg.key) : null;
      if (!found || found.device_id !== att.deviceId) {
        this.closeWith(ws, CLOSE.UNAUTHORIZED, "unknown or revoked key", "unauthorized");
        return;
      }
      att.keyId = found.id;
    } else if (!(await db.isKeyActive(this.env.DB, att.keyId))) {
      this.closeWith(ws, CLOSE.REVOKED, "key revoked", "unauthorized");
      return;
    }
    let manifest: Manifest;
    try {
      manifest = validateManifest(msg.manifest);
    } catch (e) {
      const err = e as ProtocolError;
      this.closeWith(ws, err.code === "too_large" ? CLOSE.TOO_LARGE : CLOSE.PROTOCOL, err.message, err.code);
      return;
    }

    // A new connection replaces the old one. A screen stream belonged to the old connection.
    const replaced = this.deviceSockets().filter((o) => o !== ws && (o.deserializeAttachment() as Attachment | null)?.welcomed);
    if (replaced.length) {
      await this.endViewers("the device reconnected");
      // Usually the same agent reconnecting; two agents using one device key (say the PC agent and
      // the app on the instrument) take turns this way, so the owner sees it in the device's events.
      const before = (replaced[0].deserializeAttachment() as Attachment).agentVersion ?? null;
      const now = typeof msg.agent_version === "string" ? msg.agent_version.slice(0, 100) : null;
      // A reconnect after a network glitch replaces a stale connection of the same agent: info.
      // Another agent (e.g. PC agent and the app) is worth a warning: they would take turns.
      if (before !== now) {
        await this.storeEvent("connection_replaced", { previous_agent: before, new_agent: now, hint: "two different agents use this device's key and replace each other: stop one, or give it its own device" }, "warning");
      } else {
        await this.storeEvent("connection_replaced", { previous_agent: before, new_agent: now }, "info");
      }
    }
    for (const other of this.deviceSockets()) {
      if (other === ws) continue;
      this.replacePendingFor(other, ws);
      this.closeWith(other, CLOSE.REPLACED, "replaced by a newer connection");
    }

    att.welcomed = true;
    att.agentVersion = typeof msg.agent_version === "string" ? msg.agent_version.slice(0, 100) : undefined;
    att.liveOk = Array.isArray(msg.features) && msg.features.includes("telemetry_live");
    ws.serializeAttachment(att);
    await this.storeManifest(manifest);
    await this.ctx.storage.put({
      agent_version: att.agentVersion ?? null,
      connected_since: new Date(att.connectedAt).toISOString(),
    });
    this.sendJson(ws, {
      type: "welcome",
      protocol: PROTOCOL_VERSION,
      device_id: att.deviceId,
      server_time: new Date().toISOString(),
      ping_interval_s: PING_INTERVAL_S,
      offline_after_s: OFFLINE_AFTER_S,
      max_frame_bytes: MAX_FRAME_BYTES,
      chunk_bytes: CHUNK_BYTES,
      // Optional features this hub understands (PROTOCOL.md section 3.2).
      features: ["telemetry", "event_levels", "remote_screen", "telemetry_live", "files", "manifest"],
      telemetry_interval_s: this.telemetryIntervalS(),
    });
    // a page watches already (e.g. the device reconnected): live rate from the start
    if (att.liveOk && this.liveSockets(true).length) this.sendJson(ws, { type: "telemetry_live", on: true, period_s: LIVE_PERIOD_S, for_s: LIVE_LEASE_S });
    this.sendAgain(ws, await this.effectiveManifest(manifest));
    this.pushState(); // online, perhaps with other actions
    await this.scheduleAlarm(Date.now() + ALARM_INTERVAL_MS);
    try {
      await db.updateDeviceInfo(this.env.DB, att.deviceId, manifest.kind, manifest.model);
      await db.touchKey(this.env.DB, att.keyId);
    } catch (e) {
      console.error("D1 update after hello failed", e);
    }
  }

  /** Keeps the owner's choices: a category they set (e.g. the camera to free mode) also covers actions the
   *  device added since; choices per action stay as they are. */
  private async storeManifest(manifest: Manifest): Promise<void> {
    const cats = (await this.ctx.storage.get<Record<string, Access>>("category_access")) ?? {};
    if (Object.keys(cats).length) {
      let ov = (await this.ctx.storage.get<Record<string, Access>>("access_overrides")) ?? {};
      for (const [cat, level] of Object.entries(cats)) ov = categoryOverrides(manifest.actions, cat, level, ov);
      await this.ctx.storage.put("access_overrides", ov);
    }
    await this.ctx.storage.put("manifest", manifest);
  }

  /** A device's new manifest on the open connection (PROTOCOL.md section 3.13). A bad one is answered
   *  with an error and changes nothing. */
  private async handleManifest(ws: WebSocket, att: Attachment, msg: Record<string, unknown>): Promise<void> {
    let manifest: Manifest;
    try {
      manifest = validateManifest(msg.manifest);
    } catch (e) {
      const err = e as ProtocolError;
      this.sendJson(ws, { type: "error", code: err.code, message: `manifest not taken: ${err.message}` });
      return;
    }
    const old = await this.ctx.storage.get<Manifest>("manifest");
    if (JSON.stringify(old) === JSON.stringify(manifest)) return;
    await this.storeManifest(manifest);
    this.pushState();
    if (old?.kind !== manifest.kind || old?.model !== manifest.model) {
      try {
        await db.updateDeviceInfo(this.env.DB, att.deviceId, manifest.kind, manifest.model);
      } catch (e) {
        console.error("D1 update after manifest failed", e);
      }
    }
  }

  private handleResponse(ws: WebSocket, msg: Record<string, unknown>): void {
    const id = typeof msg.id === "string" ? msg.id : "";
    const p = this.pending.get(id);
    if (!p || p.ws !== ws) {
      this.sendJson(ws, { type: "error", code: "unknown_request", message: "no pending request with this id", id });
      return;
    }
    const ok = msg.ok === true;
    const error = typeof msg.error === "string" ? msg.error.slice(0, 4000) : undefined;
    if (msg.chunks !== undefined) {
      try {
        p.assembler = new ChunkAssembler(msg);
        p.head = { ok, error };
      } catch (e) {
        this.finish(p, fail(`invalid chunked response: ${(e as Error).message}`));
      }
      return;
    }
    this.finish(p, { ok, content: normalizeContent(msg.content), error: ok ? error : error ?? "device reported an error" });
  }

  private handleChunk(ws: WebSocket, msg: Record<string, unknown>): void {
    const id = typeof msg.id === "string" ? msg.id : "";
    const p = this.pending.get(id);
    if (!p || p.ws !== ws || !p.assembler) {
      this.sendJson(ws, { type: "error", code: "unknown_request", message: "no chunked response pending with this id", id });
      return;
    }
    let done: boolean;
    try {
      done = p.assembler.add(msg);
    } catch (e) {
      this.finish(p, fail(`chunk error: ${(e as Error).message}`));
      return;
    }
    if (!done) return;
    let content: ContentItem[];
    try {
      content = p.assembler.content();
    } catch (e) {
      this.finish(p, fail(`chunk error: ${(e as Error).message}`));
      return;
    }
    this.finish(p, { ok: p.head!.ok, content, error: p.head!.error });
  }

  private async handleEvent(msg: Record<string, unknown>): Promise<void> {
    const name = typeof msg.name === "string" ? msg.name.slice(0, 64) : "";
    if (!name) throw new ProtocolError("bad_message", "event needs a name");
    let data = (msg.data ?? null) as JsonValue;
    if (JSON.stringify(data).length > MAX_EVENT_BYTES) data = { truncated: true };
    await this.storeEvent(name, data, normalizeLevel(msg.level), parseClears(msg.clears));
  }

  private async storeEvent(name: string, data: JsonValue, level: StoredEvent["level"], clears?: string[]): Promise<void> {
    const events = ((await this.ctx.storage.get<StoredEvent[]>("events")) ?? []).slice(-(MAX_EVENTS - 1));
    events.push({ ts: new Date().toISOString(), name, data, level, ...(clears ? { clears } : {}) });
    await this.ctx.storage.put("events", events);
    if (level !== "info" || clears) this.pushState(); // the device's alert may have changed
  }

  /** A person dismissed the device's alerts in the dashboard: everything up to now is no longer shown
   *  as the device's alert (the events themselves stay). */
  async acknowledgeAlerts(): Promise<void> {
    await this.ctx.storage.put("alerts_ack", new Date().toISOString());
    this.pushState();
  }

  private handleTelemetry(msg: Record<string, unknown>): void {
    const now = Date.now();
    const samples = parseTelemetry(msg, now);
    if (!samples.length) return;
    this.telemetryBuf.push(...samples);
    const last = samples[samples.length - 1];
    if (!this.telemetryLatest || last.t >= this.telemetryLatest.t) this.telemetryLatest = last;
    this.flushTelemetry(now, this.telemetryBuf.length >= TELEMETRY_MAX_BUFFER);
    // the newest sample to the pages that watch (stored rows stay one per interval)
    const sockets = this.liveSockets(true);
    if (sockets.length && this.telemetryLatest === last) {
      const frame = JSON.stringify({ type: "telemetry", t: new Date(last.t).toISOString(), values: last.v });
      for (const s of sockets) {
        try {
          s.send(frame);
        } catch {
          /* page gone */
        }
      }
    }
  }

  // -- live pages (PROTOCOL.md section 3.12): dashboard pages that watch the device's state, and those
  // that also show its values. Everything is sent when it changes: no timers, so the object can sleep
  // (hibernate) between two messages, and messages to pages cost nothing on Cloudflare's plans.

  /** The pages that watch this device; valuesOnly: those that show its telemetry. */
  private liveSockets(valuesOnly = false): WebSocket[] {
    return this.ctx.getWebSockets("live").filter((ws) => {
      const live = ws.readyState === WebSocket.OPEN ? (ws.deserializeAttachment() as Attachment | null)?.live : undefined;
      return !!live && (!valuesOnly || live.values);
    });
  }

  private statePending = false;
  private stateChain: Promise<void> = Promise.resolve();

  /**
   * Sends the device's state to the pages that watch it (after a change, and to a page that opens).
   * One after the other, so an older state never follows a newer one; changes close together share one.
   */
  private pushState(): void {
    if (this.statePending || !this.liveSockets().length) return;
    this.statePending = true;
    this.stateChain = this.stateChain
      .then(async () => {
        this.statePending = false; // a change from here on needs another push
        const sockets = this.liveSockets();
        if (!sockets.length) return;
        const deviceId = (sockets[0].deserializeAttachment() as Attachment).deviceId;
        const [s, row] = await Promise.all([this.status(deviceId), db.getDevice(this.env.DB, deviceId)]);
        if (!row) return; // deleted meanwhile
        const frame = {
          type: "state",
          online: s.online,
          last_seen: s.last_seen,
          read_only: !!row.read_only,
          outputs: s.manifest?.outputs !== false,
          last_image_id: s.last_image_id,
          last_alert: s.last_alert,
          telemetry_latest: s.telemetry_latest,
          manifest_rev: textHash(JSON.stringify(s.manifest)),
        };
        for (const ws of this.liveSockets()) this.sendJson(ws, frame);
      })
      .catch((e) => console.error("state push failed", e));
    this.ctx.waitUntil(this.stateChain);
  }

  /** A page says whether it shows the device's values: {"type": "watch", "values": true}. Anything else is ignored. */
  private handleLiveMessage(ws: WebSocket, att: Attachment, message: string | ArrayBuffer): void {
    if (typeof message !== "string" || message.length > 200) return;
    let m: { type?: unknown; values?: unknown } | null = null;
    try {
      m = JSON.parse(message);
    } catch {
      return;
    }
    if (m?.type !== "watch" || typeof m.values !== "boolean" || m.values === att.live!.values) return;
    const before = this.liveSockets(true).length;
    att.live!.values = m.values;
    ws.serializeAttachment(att);
    const after = this.liveSockets(true).length;
    if (!before !== !after) this.sendLiveToDevice(after > 0);
  }

  private async openLive(deviceId: string, login: string, values: boolean): Promise<Response> {
    const pair = new WebSocketPair();
    const [client, server] = [pair[0], pair[1]];
    const others = this.liveSockets();
    if (others.length >= LIVE_MAX_SOCKETS) {
      // the oldest page gives way (a tab left open somewhere): it falls back to polling
      this.closeWith(others[0], LIVE_FULL_CLOSE, "too many pages watch this device");
    }
    this.ctx.acceptWebSocket(server, ["live"]);
    const now = Date.now();
    const att: Attachment = { deviceId, keyId: null, welcomed: false, connectedAt: now, lastRx: now, live: { login, openedAt: now, values } };
    server.serializeAttachment(att);
    const last = this.telemetryLatest;
    if (last && values) this.sendJson(server, { type: "telemetry", t: new Date(last.t).toISOString(), values: last.v });
    if (values && this.liveSockets(true).length === 1) this.sendLiveToDevice(true);
    this.pushState();
    return new Response(null, { status: 101, webSocket: client });
  }

  private liveGone(ws: WebSocket): void {
    try {
      ws.close(1000, "bye");
    } catch {
      /* already closed */
    }
    if ((ws.deserializeAttachment() as Attachment).live?.values && !this.liveSockets(true).some((o) => o !== ws)) this.sendLiveToDevice(false);
  }

  private renewLive(): void {
    if (this.liveSockets(true).length) this.sendLiveToDevice(true);
  }

  /** Asks the device for live values (or its normal rate again), if it offers them. */
  private sendLiveToDevice(on: boolean): void {
    const dev = this.activeSocket();
    if (!dev || !(dev.deserializeAttachment() as Attachment).liveOk) return;
    this.sendJson(dev, on ? { type: "telemetry_live", on: true, period_s: LIVE_PERIOD_S, for_s: LIVE_LEASE_S } : { type: "telemetry_live", on: false });
  }

  // -- RPC: called by the Worker ------------------------------------------------------------

  async status(deviceId: string): Promise<DeviceStatus> {
    const ws = this.activeSocket();
    const stored = await this.ctx.storage.get(["manifest", "agent_version", "connected_since", "last_seen", "access_overrides", "category_access"]);
    // Newest of: the stored value (set on disconnect) and any welcomed socket, even a stale one.
    let last = Date.parse((stored.get("last_seen") as string | undefined) ?? "") || 0;
    for (const s of this.deviceSockets()) {
      const att = s.deserializeAttachment() as Attachment | null;
      if (att?.welcomed) last = Math.max(last, this.lastTraffic(s, att));
    }
    const lastSeen = last ? new Date(last).toISOString() : null;
    const scpi = (stored.get("access_overrides") as Record<string, Access> | undefined)?.scpi;
    return {
      device_id: deviceId,
      online: !!ws,
      last_seen: lastSeen,
      connected_since: ws ? ((stored.get("connected_since") as string) ?? null) : null,
      agent_version: (stored.get("agent_version") as string | undefined) ?? null,
      manifest: await this.effectiveManifest((stored.get("manifest") as Manifest | undefined) ?? null),
      queue_length: this.queue.length + this.beside.length,
      busy: this.queue.busy,
      last_image_id: this.lastImageId(),
      telemetry_latest: this.latestTelemetry(),
      last_alert: activeAlert((await this.ctx.storage.get<StoredEvent[]>("events")) ?? [], (await this.ctx.storage.get<string>("alerts_ack")) ?? null),
      scpi_access: scpi ?? "normal",
      // an action of the instrument set by hand ends its one choice, but what it withheld stays withheld (as raw SCPI)
      category_access: { ...(scpi ? { [REST]: scpi } : {}), ...(stored.get("category_access") as Record<string, Access> | undefined) },
    };
  }

  async events(limit = 20, level?: EventLevel): Promise<StoredEvent[]> {
    let ev = (await this.ctx.storage.get<StoredEvent[]>("events")) ?? [];
    if (level) {
      const rank = { info: 0, warning: 1, alarm: 2 };
      ev = ev.filter((e) => rank[e.level ?? "info"] >= rank[level]);
    }
    return ev.slice(-limit).reverse();
  }

  /** Run a device action (queued) or an emergency stop (immediate). Writes the audit log. */
  async call(input: CallInput): Promise<DeviceResult> {
    const t0 = Date.now();
    let result: Omit<DeviceResult, "duration_ms">;
    let record = false;
    try {
      ({ result, record } = await this.callInner(input));
    } catch (e) {
      result = fail(e instanceof ProtocolError ? e.message : `hub error: ${String(e)}`);
    }
    const duration_ms = Date.now() - t0;
    const file = result.ok && result.content.some((c) => c.type === "data");
    if (record && !file && !input.noHistory && result.ok && result.content.length) {
      try {
        this.recordHistory(input, result.content);
      } catch (e) {
        console.error("history write failed", e);
      }
    }
    // a file's download is one entry: its first piece
    if (file && Number((input.args as Record<string, unknown> | undefined)?.offset ?? 0) > 0) return { ...result, duration_ms };
    try {
      await db.writeAudit(this.env.DB, {
        caller: input.caller,
        tool: input.confirmed ? `${input.tool}+confirm` : input.tool,
        device_id: input.deviceId,
        action: input.action,
        args: summarizeArgs(input.args),
        ok: result.ok,
        error: result.error ?? null,
        duration_ms,
      });
    } catch (e) {
      console.error("audit write failed", e);
    }
    return { ...result, duration_ms };
  }

  /** Runs the request. `record`: the result belongs in the measurement history. */
  private async callInner(input: CallInput): Promise<{ result: Omit<DeviceResult, "duration_ms">; record: boolean }> {
    let record = false;
    const result = await this.callChecked(input, (r) => (record = r));
    return { result, record };
  }

  private async callChecked(input: CallInput, setRecord: (r: boolean) => void): Promise<Omit<DeviceResult, "duration_ms">> {
    const ws = this.activeSocket();
    if (!ws) return fail(`device '${input.deviceId}' is offline`);
    const manifest = await this.effectiveManifest((await this.ctx.storage.get<Manifest>("manifest")) ?? null);
    if (!manifest) return fail("device has not sent a manifest");

    let args: Record<string, unknown>;
    let mutating: boolean;
    let concurrent = false;
    if (input.action === "scpi") {
      if (!manifest.supports_scpi) return fail("this device does not support raw SCPI");
      const a = (input.args ?? {}) as Record<string, unknown>;
      const command = validateScpiCommand(a.command);
      args = { command };
      if (a.timeout_ms !== undefined) args.timeout_ms = a.timeout_ms;
      mutating = !isQuery(command);
      const denied = scpiAccessError(await this.scpiAccess(), !mutating, input.source, input.confirmed === true);
      if (denied) return fail(denied);
    } else {
      const spec = manifest.actions.find((a) => a.name === input.action);
      if (!spec) {
        return fail(`unknown action '${input.action}'. Available: ${manifest.actions.map((a) => a.name).join(", ")}${manifest.supports_scpi ? ", scpi" : ""}`);
      }
      const denied = accessError(withUses(manifest, spec, input.args), input.source, input.confirmed === true);
      if (denied) return fail(denied);
      args = validateArgs(input.args, spec.input_schema);
      mutating = spec.mutating;
      concurrent = spec.concurrent === true;
      // Reading actions of the manifest are kept as measurement history (not raw SCPI), and those
      // that declare history although they change something (measure on a scope).
      setRecord((!mutating || spec.history === true) && input.action !== "emergency_stop");
    }

    if (input.action === "emergency_stop") {
      return this.send(ws, "emergency_stop", {}, ESTOP_TIMEOUT_MS, requestBy(input));
    }
    if (mutating) {
      const row = await db.getDevice(this.env.DB, input.deviceId);
      if (row?.read_only) {
        return fail(
          input.action === "scpi"
            ? "device is read-only: only SCPI queries (commands ending in '?') are allowed"
            : `device is read-only: action '${input.action}' changes the instrument and is refused`,
        );
      }
    }
    const timeout = Math.min(Math.max(Math.floor(input.timeoutMs ?? DEFAULT_TIMEOUT_MS), 100), MAX_TIMEOUT_MS);
    return (concurrent ? this.beside : this.queue).run(async () => {
      // The owner may have changed who may run it (e.g. a camera switched off) while it waited.
      if (input.action === "scpi") {
        const denied = scpiAccessError(await this.scpiAccess(), !mutating, input.source, input.confirmed === true);
        if (denied) return fail(`${denied} (changed while the command waited in the queue; it was not sent)`);
      } else if (input.action !== "emergency_stop") {
        const now = await this.effectiveManifest((await this.ctx.storage.get<Manifest>("manifest")) ?? null);
        const spec = now?.actions.find((a) => a.name === input.action);
        const denied = spec ? accessError(withUses(now!, spec, args), input.source, input.confirmed === true) : `action '${input.action}' is gone`;
        if (denied) return fail(`${denied} (changed while '${input.action}' waited in the queue; it was not sent)`);
      }
      // Read-only may have been switched on while this request waited in the queue.
      if (mutating && (await db.getDevice(this.env.DB, input.deviceId))?.read_only) {
        return fail(`device was switched to read-only while '${input.action}' waited in the queue; it was not sent`);
      }
      const sock = this.activeSocket();
      if (!sock) return fail(`device '${input.deviceId}' went offline`);
      return this.send(sock, input.action, args, timeout, requestBy(input),
        !mutating && input.action !== "scpi" ? (spec, m) => accessError(withUses(m, spec, args), input.source, input.confirmed === true) : undefined);
    });
  }

  /** Close connections that use a revoked key (or all, with keyId null). */
  async disconnect(keyId: string | null, code: number = CLOSE.REVOKED, reason = "key revoked"): Promise<number> {
    let n = 0;
    for (const ws of this.ctx.getWebSockets()) {
      const att = ws.deserializeAttachment() as Attachment | null;
      if (keyId === null || att?.keyId === keyId) {
        this.closeWith(ws, code, reason, code === CLOSE.REVOKED ? "unauthorized" : undefined);
        await this.onGone(ws, reason);
        n++;
      }
    }
    return n;
  }

  /** The owner's setting per category (camera, microphone, ...) where one is set for the whole category. */
  async categoryAccess(): Promise<Record<string, Access>> {
    return (await this.ctx.storage.get<Record<string, Access>>("category_access")) ?? {};
  }

  /**
   * The owner sets who may use a whole category (e.g. the microphone), each action as far as it
   * allows; null goes back to the device's own levels. Written to the audit log.
   */
  async setCategoryAccess(deviceId: string, category: string, access: Access | null, caller: string): Promise<{ ok: boolean; error?: string; access?: Access | null }> {
    const m = await this.ctx.storage.get<Manifest>("manifest");
    let error: string | null = null;
    if (!m || !hasCategory(m, category)) error = `unknown category '${category}'`;
    else if (access !== null && !(ACCESS_LEVELS as readonly unknown[]).includes(access)) error = `unknown access level ${JSON.stringify(access)}`;
    if (!error) {
      const overrides = (await this.ctx.storage.get<Record<string, Access>>("access_overrides")) ?? {};
      await this.ctx.storage.put("access_overrides", categoryOverrides(m!.actions, category, access, overrides));
      const cats = await this.categoryAccess();
      if (access === null) delete cats[category];
      else cats[category] = access;
      await this.ctx.storage.put("category_access", cats);
      this.pushState(); // the manifest as pages see it carries the choice
    }
    try {
      await db.writeAudit(this.env.DB, {
        caller,
        tool: "dashboard",
        device_id: deviceId,
        action: "set_access",
        args: JSON.stringify({ category, access: access ?? "default" }),
        ok: !error,
        error,
        duration_ms: 0,
      });
    } catch (e) {
      console.error("audit write failed", e);
    }
    return error ? { ok: false, error } : { ok: true, access };
  }

  /** The owner's choice for raw SCPI, set with the instrument's one choice (REST). */
  private async scpiAccess(): Promise<Access | undefined> {
    return (await this.ctx.storage.get<Record<string, Access>>("access_overrides"))?.scpi;
  }

  /** The manifest with the owner's access levels applied (as AI agents and the dashboard see it). */
  private async effectiveManifest(m: Manifest | null): Promise<Manifest | null> {
    if (!m) return null;
    return manifestWithOverrides(m, await this.ctx.storage.get<Record<string, Access>>("access_overrides"));
  }

  /**
   * The owner sets who may run an action (e.g. a camera's picture mode), within what the device
   * allows (access_min); null goes back to the device's own level. Written to the audit log.
   */
  async setAccess(deviceId: string, action: string, access: Access | null, caller: string): Promise<{ ok: boolean; error?: string; access?: Access }> {
    const m = await this.ctx.storage.get<Manifest>("manifest");
    const spec = m?.actions.find((a) => a.name === action);
    let error: string | null = spec ? null : `unknown action '${action}'`;
    if (spec && access !== null) error = accessOverrideError(spec, access);
    if (spec && access === null && action === "emergency_stop") error = "emergency_stop is always allowed";
    if (!error) {
      const overrides = (await this.ctx.storage.get<Record<string, Access>>("access_overrides")) ?? {};
      // nothing chosen: the loosest level the device allows (manifestWithOverrides); anything else is kept
      if (access === null || access === accessFloor(spec!)) delete overrides[action];
      else overrides[action] = access;
      await this.ctx.storage.put("access_overrides", overrides);
      // one action set by hand: its category no longer has one setting for all
      const cat = spec!.category ?? REST;
      const cats = await this.categoryAccess();
      if (cat in cats) { delete cats[cat]; await this.ctx.storage.put("category_access", cats); }
      this.pushState();
    }
    const effective = spec ? (effectiveAction(spec, access ?? undefined).access ?? "normal") : undefined;
    try {
      await db.writeAudit(this.env.DB, {
        caller,
        tool: "dashboard",
        device_id: deviceId,
        action: "set_access",
        args: JSON.stringify({ action, access: access ?? "default" }),
        ok: !error,
        error,
        duration_ms: 0,
      });
    } catch (e) {
      console.error("audit write failed", e);
    }
    return error ? { ok: false, error } : { ok: true, access: effective };
  }

  /** Forget everything (device deleted). */
  async reset(): Promise<void> {
    await this.disconnect(null, CLOSE.REVOKED, "device deleted");
    this.telemetryBuf = [];
    this.telemetryLatest = null;
    await this.ctx.storage.deleteAll();
  }

  // -- measurement history (SQLite in this Durable Object) -------------------------------

  private ensureHistory(): void {
    this.ctx.storage.sql.exec(
      `CREATE TABLE IF NOT EXISTS history (
         id INTEGER PRIMARY KEY AUTOINCREMENT, ts TEXT NOT NULL, action TEXT NOT NULL,
         args TEXT NOT NULL, caller TEXT NOT NULL, kind TEXT NOT NULL, size INTEGER NOT NULL,
         preview TEXT NOT NULL, content TEXT NOT NULL)`,
    );
  }

  private recordHistory(input: CallInput, content: ContentItem[]): void {
    const json = JSON.stringify(content);
    if (json.length > HISTORY_MAX_ENTRY_BYTES) return;
    const image = content.find((c) => c.type === "image");
    const jsonItem = content.find((c) => c.type === "json") as { data: unknown } | undefined;
    const data = jsonItem?.data as Record<string, unknown> | undefined;
    const audio = content.some((c) => c.type === "audio");
    const kind = image ? "image" : audio ? "audio" : data && (data.summary || data.decimated) ? "waveform" : jsonItem ? "json" : "text";
    const file = content.find((c) => c.type === "file") as { name: string } | undefined;
    const firstText = content.find((c) => c.type === "text") as { text: string } | undefined;
    const preview = image ? "" : (jsonItem ? JSON.stringify(jsonItem.data) : (firstText?.text ?? file?.name ?? "")).slice(0, 300);
    this.ensureHistory();
    this.ctx.storage.sql.exec(
      "INSERT INTO history (ts, action, args, caller, kind, size, preview, content) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
      new Date().toISOString(),
      input.action,
      summarizeArgs(input.args),
      input.caller,
      kind,
      json.length,
      preview,
      json,
    );
    this.ctx.storage.sql.exec(
      "DELETE FROM history WHERE id <= (SELECT id FROM history ORDER BY id DESC LIMIT 1 OFFSET ?)",
      HISTORY_MAX_ENTRIES,
    );
    if (image) this.pushState();
  }

  private lastImageId(): number | null {
    this.ensureHistory();
    // a screenshot or a camera picture: not another action's image (a recording's spectrogram on a phone)
    const row = this.ctx.storage.sql.exec<{ id: number }>("SELECT id FROM history WHERE kind = 'image' AND action IN ('screenshot', 'capture') ORDER BY id DESC LIMIT 1").toArray()[0];
    return row ? row.id : null;
  }

  /** Newest first, without the stored content. */
  async history(limit = HISTORY_MAX_ENTRIES): Promise<HistoryEntry[]> {
    this.ensureHistory();
    const n = Math.max(1, Math.min(HISTORY_MAX_ENTRIES, Math.floor(limit)));
    return this.ctx.storage.sql
      .exec<HistoryEntry & Record<string, string | number>>(
        "SELECT id, ts, action, args, caller, kind, size, preview FROM history ORDER BY id DESC LIMIT ?",
        n,
      )
      .toArray()
      .map((r) => ({ ...r }) as HistoryEntry);
  }

  /** One entry with its full content (as returned by the device). */
  async historyItem(id: number): Promise<(HistoryEntry & { content: ContentItem[] }) | null> {
    this.ensureHistory();
    const row = this.ctx.storage.sql
      .exec<Record<string, string | number>>("SELECT id, ts, action, args, caller, kind, size, preview, content FROM history WHERE id = ?", id)
      .toArray()[0];
    if (!row) return null;
    const { content, ...meta } = row;
    return { ...(meta as unknown as HistoryEntry), content: JSON.parse(String(content)) as ContentItem[] };
  }

  /** The first image of an entry, for thumbnails and the full-size view. */
  async historyImage(id: number): Promise<{ mime_type: string; data: string } | null> {
    const item = await this.historyItem(id);
    const img = item?.content.find((c) => c.type === "image") as { mime_type: string; data: string } | undefined;
    return img ? { mime_type: img.mime_type, data: img.data } : null;
  }

  // -- telemetry (SQLite in this Durable Object) ------------------------------------------
  // One row per flush: k = time of its newest sample in Unix ms (rowid, so range queries use the
  // primary key and read only the rows they need), t_first = its oldest sample, samples = JSON.

  private telemetryIntervalS(): number {
    const v = Number(this.env.TELEMETRY_INTERVAL_S);
    return Number.isFinite(v) && v >= 1 ? v : TELEMETRY_DEFAULT_INTERVAL_S;
  }

  private telemetryRetentionMs(): number {
    const v = Number(this.env.TELEMETRY_RETENTION_H);
    return (Number.isFinite(v) && v > 0 ? v : TELEMETRY_DEFAULT_RETENTION_H) * 3600_000;
  }

  private ensureTelemetry(): void {
    this.ctx.storage.sql.exec("CREATE TABLE IF NOT EXISTS telemetry (k INTEGER PRIMARY KEY, t_first INTEGER NOT NULL, samples TEXT NOT NULL)");
  }

  /** Write the buffered samples as one row if the interval has passed (or `force`). */
  private flushTelemetry(now: number, force = false): void {
    if (!this.telemetryBuf.length) return;
    if (!force && now - this.telemetryLastFlush < this.telemetryIntervalS() * 1000) return;
    const samples = this.telemetryBuf.sort((a, b) => a.t - b.t);
    this.telemetryBuf = [];
    this.telemetryLastFlush = now;
    try {
      this.ensureTelemetry();
      const prev = this.ctx.storage.sql.exec<{ k: number }>("SELECT k FROM telemetry ORDER BY k DESC LIMIT 1").toArray()[0]?.k ?? 0;
      const k = Math.max(samples[samples.length - 1].t, prev + 1);
      this.ctx.storage.sql.exec("INSERT INTO telemetry (k, t_first, samples) VALUES (?, ?, ?)", k, samples[0].t, JSON.stringify(samples));
      if (now - this.telemetryLastPrune > TELEMETRY_PRUNE_EVERY_MS) {
        this.telemetryLastPrune = now;
        this.ctx.storage.sql.exec("DELETE FROM telemetry WHERE k < ?", now - this.telemetryRetentionMs());
      }
    } catch (e) {
      console.error("telemetry write failed", e);
    }
  }

  private latestTelemetry(): DeviceStatus["telemetry_latest"] {
    let last = this.telemetryLatest;
    if (!last) {
      this.ensureTelemetry();
      const row = this.ctx.storage.sql.exec<{ samples: string }>("SELECT samples FROM telemetry ORDER BY k DESC LIMIT 1").toArray()[0];
      if (row) {
        const arr = JSON.parse(row.samples) as TelemetrySample[];
        last = arr[arr.length - 1] ?? null;
      }
    }
    return last ? { t: new Date(last.t).toISOString(), values: last.v } : null;
  }

  /**
   * Telemetry in [fromMs, toMs], compact (see summarizeTelemetry). Includes unwritten samples.
   * Rows are read one at a time and aggregated on the fly: memory stays bounded by the output size
   * (channels x maxPoints), not by the number of samples in the range.
   */
  async telemetry(opts: { fromMs: number; toMs: number; maxPoints?: number; channels?: string[] }): Promise<TelemetryResult> {
    this.ensureTelemetry();
    const agg = new TelemetryAggregator(opts.fromMs, opts.toMs, opts.maxPoints ?? 100, opts.channels);
    const cursor = this.ctx.storage.sql.exec<{ samples: string }>(
      "SELECT samples FROM telemetry WHERE k >= ? AND t_first <= ? ORDER BY k",
      opts.fromMs,
      opts.toMs,
    );
    for (const row of cursor) for (const sample of JSON.parse(row.samples) as TelemetrySample[]) agg.add(sample);
    for (const sample of this.telemetryBuf) agg.add(sample);
    const manifest = await this.ctx.storage.get<Manifest>("manifest");
    const units = Object.fromEntries((manifest?.telemetry ?? []).map((c) => [c.name, c.unit]));
    return {
      from: new Date(opts.fromMs).toISOString(),
      to: new Date(opts.toMs).toISOString(),
      channels: agg.result(units),
      // "latest" means the newest sample overall, not only within the range
      latest: this.latestTelemetry(),
    };
  }

  /**
   * For the CSV export (read in pages, so neither the Durable Object nor one RPC answer holds the whole
   * file): the channels of the samples in [fromMs, toMs] (declared ones first) and how many there are.
   */
  async telemetryCsvInfo(opts: { fromMs: number; toMs: number }): Promise<{ channels: string[]; samples: number }> {
    this.ensureTelemetry();
    const seen = new Set<string>();
    let n = 0;
    const take = (s: TelemetrySample) => {
      if (s.t < opts.fromMs || s.t > opts.toMs) return;
      n++;
      for (const k in s.v) seen.add(k);
    };
    const cursor = this.ctx.storage.sql.exec<{ samples: string }>("SELECT samples FROM telemetry WHERE k >= ? AND t_first <= ? ORDER BY k", opts.fromMs, opts.toMs);
    for (const row of cursor) for (const s of JSON.parse(row.samples) as TelemetrySample[]) take(s);
    for (const s of this.telemetryBuf) take(s);
    const declared = ((await this.ctx.storage.get<Manifest>("manifest"))?.telemetry ?? []).map((c) => c.name);
    return { channels: [...declared.filter((c) => seen.has(c)), ...[...seen].filter((c) => !declared.includes(c))], samples: n };
  }

  /**
   * One page of the CSV export: the rows after stored row [afterK] (0: from the start), oldest first,
   * the first [skip] samples left out (the oldest, when the export is longer than its limit). The last
   * page (nextK null) also has the samples not written yet.
   */
  async telemetryCsvPage(opts: { fromMs: number; toMs: number; channels: string[]; afterK: number; skip: number; rows?: number }): Promise<{ csv: string; nextK: number | null; skip: number }> {
    this.ensureTelemetry();
    const limit = Math.max(1, Math.min(opts.rows ?? 50, 500)); // stored rows hold up to 600 samples each
    const rows = this.ctx.storage.sql
      .exec<{ k: number; samples: string }>(
        "SELECT k, samples FROM telemetry WHERE k >= ? AND k > ? AND t_first <= ? ORDER BY k LIMIT ?",
        opts.fromMs, opts.afterK, opts.toMs, limit,
      )
      .toArray();
    let skip = opts.skip;
    const keep: TelemetrySample[] = [];
    const take = (s: TelemetrySample) => {
      if (s.t < opts.fromMs || s.t > opts.toMs) return;
      if (skip > 0) skip--;
      else keep.push(s);
    };
    for (const row of rows) for (const s of JSON.parse(row.samples) as TelemetrySample[]) take(s);
    const last = rows.length < limit;
    if (last) for (const s of [...this.telemetryBuf].sort((a, b) => a.t - b.t)) take(s);
    return { csv: telemetryCsvRows(keep, opts.channels), nextK: last ? null : rows[rows.length - 1].k, skip };
  }

  // -- internals ----------------------------------------------------------------------------

  private send(ws: WebSocket, action: string, args: Record<string, unknown>, timeoutMs: number, by?: RequestBy, repeat?: Denied): Promise<Omit<DeviceResult, "duration_ms">> {
    const id = randomId();
    return new Promise((resolve) => {
      const p: Pending = {
        id,
        action,
        ws,
        resolve,
        timer: setTimeout(() => {
          // the request may have moved to a new connection meanwhile, under a new id
          if (!this.pending.has(p.id)) return;
          this.pending.delete(p.id);
          this.sendJson(p.ws, { type: "cancel", id: p.id, reason: "timeout" });
          resolve(fail(`timeout: no complete response from the device within ${timeoutMs} ms`));
        }, timeoutMs),
        ...(repeat ? { again: { args, by, deadline: Date.now() + timeoutMs, denied: repeat } } : {}),
      };
      this.pending.set(id, p);
      try {
        ws.send(JSON.stringify({ type: "request", id, action, args, timeout_ms: timeoutMs, ...(by ? { by } : {}) }));
      } catch (e) {
        this.finish(p, fail(`could not send to device: ${String(e)}`));
      }
    });
  }

  private finish(p: Pending, r: Omit<DeviceResult, "duration_ms">): void {
    if (!this.pending.has(p.id)) return;
    this.pending.delete(p.id);
    clearTimeout(p.timer);
    p.resolve(r);
  }

  private failPendingFor(ws: WebSocket, error: string): void {
    for (const p of [...this.pending.values()]) {
      if (p.ws === ws) this.finish(p, fail(error));
    }
  }

  /**
   * A new connection replaces [old]: usually the same device after a network change, whose old
   * connection only looked alive. Its reading actions move to [ws], once each, and go out after the
   * welcome (sendAgain); what changes something is not repeated, since it may have run.
   */
  private replacePendingFor(old: WebSocket, ws: WebSocket): void {
    for (const p of [...this.pending.values()]) {
      if (p.ws !== old) continue;
      if (p.again) {
        this.pending.delete(p.id);
        p.id = randomId();
        p.ws = ws;
        p.assembler = undefined;
        p.head = undefined;
        this.pending.set(p.id, p);
      } else {
        this.finish(p, fail(`the device reconnected while '${p.action}' was on its way, so its answer is lost: it may or may not have run. Check the device's state, then try again`));
      }
    }
  }

  /** [now]: the new manifest with the owner's settings: what was allowed when it was asked may not be any more. */
  private sendAgain(ws: WebSocket, now: Manifest | null): void {
    for (const p of [...this.pending.values()]) {
      if (p.ws !== ws || !p.again) continue;
      const { args, by, deadline, denied } = p.again;
      p.again = undefined; // once: two agents with one key would pass it back and forth
      const spec = now?.actions.find((a) => a.name === p.action);
      const no = !spec || spec.mutating ? `action '${p.action}' is gone` : denied(spec, now!);
      if (no) {
        this.finish(p, fail(`${no} (changed while the device reconnected; '${p.action}' was not sent again)`));
        continue;
      }
      this.sendJson(ws, { type: "request", id: p.id, action: p.action, args, timeout_ms: Math.max(100, deadline - Date.now()), ...(by ? { by } : {}) });
    }
  }

  private async onGone(ws: WebSocket, reason: string): Promise<void> {
    this.failPendingFor(ws, reason);
    const att = ws.deserializeAttachment() as Attachment | null;
    // Only the device's own (welcomed) connection ends the screen sessions: a socket that never
    // authenticated, or one a newer connection replaced, must not.
    if (att?.welcomed && !this.deviceSockets().some((o) => o !== ws && (o.deserializeAttachment() as Attachment | null)?.welcomed)) {
      await this.endViewers("the device disconnected");
    }
    this.flushTelemetry(Date.now(), true);
    if (att?.welcomed) {
      const prev = Date.parse((await this.ctx.storage.get<string>("last_seen")) ?? "") || 0;
      await this.ctx.storage.put("last_seen", new Date(Math.max(prev, this.lastTraffic(ws, att))).toISOString());
      // Only one welcomed connection exists; mark it gone so status() does not report it.
      att.welcomed = false;
      try {
        ws.serializeAttachment(att);
      } catch {
        /* socket already gone */
      }
      this.pushState(); // offline
    }
  }

  // -- remote screen (PROTOCOL.md section 3.11): one dashboard viewer at a time -------------------

  private deviceSockets(): WebSocket[] {
    return this.ctx.getWebSockets().filter((ws) => {
      const att = ws.deserializeAttachment() as Attachment | null;
      return !att?.viewer && !att?.live;
    });
  }

  private async endViewers(why: string): Promise<void> {
    for (const v of this.viewerSockets()) {
      this.sendJson(v, { type: "closed", reason: why });
      await this.viewerGone(v, "device disconnected");
      this.closeWith(v, 1000, "device disconnected");
    }
  }

  // the device's read-only flag for taps, read from D1 at most once a second
  private readOnlyCache: { value: boolean; at: number } | null = null;

  private async isReadOnly(deviceId: string, fresh = false): Promise<boolean> {
    const now = Date.now();
    if (fresh || !this.readOnlyCache || now - this.readOnlyCache.at > 1000) {
      this.readOnlyCache = { value: !!(await db.getDevice(this.env.DB, deviceId))?.read_only, at: now };
    }
    return this.readOnlyCache.value;
  }

  private viewerSockets(): WebSocket[] {
    return this.ctx.getWebSockets().filter((ws) => !!(ws.deserializeAttachment() as Attachment | null)?.viewer?.sid);
  }

  /** What the device declared for its remote screen (none: it offers none). */
  private async remoteScreen() {
    return (await this.ctx.storage.get<Manifest>("manifest"))?.remote_screen ?? null;
  }

  // screen data counted per stream, for the audit entry when the session ends
  private screenStats = new Map<number, { frames: number; bytes: number }>();
  // streams the device still sends although no viewer has them: told to stop once
  private strayStreams = new Set<number>();

  private async openViewer(deviceId: string, login: string): Promise<Response> {
    const pair = new WebSocketPair();
    const [client, server] = [pair[0], pair[1]];
    this.ctx.acceptWebSocket(server, ["viewer"]);
    const now = Date.now();
    const att: Attachment = { deviceId, keyId: null, welcomed: false, connectedAt: now, lastRx: now, viewer: { login, sid: 0, openedAt: now } };
    server.serializeAttachment(att);
    const screen = await this.remoteScreen();
    const dev = this.activeSocket();
    if (!screen || !dev) {
      this.sendJson(server, { type: "closed", reason: !screen ? "this device offers no remote screen (it is switched on in the agent's configuration)" : "the device is offline" });
      this.closeWith(server, 1000, "unavailable");
      return new Response(null, { status: 101, webSocket: client });
    }
    // one viewer at a time (the instrument serves one): the newest takes over
    for (const v of this.viewerSockets()) {
      this.sendJson(v, { type: "closed", reason: "the remote screen was opened somewhere else" });
      await this.viewerGone(v, "opened somewhere else");
      this.closeWith(v, 1000, "replaced");
    }
    const sid = 1 + (crypto.getRandomValues(new Uint16Array(1))[0] % 65535);
    att.viewer!.sid = sid;
    server.serializeAttachment(att);
    this.screenStats.set(sid, { frames: 0, bytes: 0 });
    this.strayStreams.delete(sid);
    this.sendJson(dev, { type: "screen_open", sid });
    const readOnly = !!(await db.getDevice(this.env.DB, deviceId))?.read_only;
    this.sendJson(server, { type: "ready", codec: screen.codec, width: screen.width, height: screen.height, read_only: readOnly, max_session_s: SCREEN_MAX_SESSION_MS / 1000 });
    await this.auditScreen(login, deviceId, { event: "open" }, true, null, 0);
    await this.scheduleAlarm(now + ALARM_INTERVAL_MS);
    return new Response(null, { status: 101, webSocket: client });
  }

  /** The dashboard changed the device's read-only flag: taps are checked against it at once. */
  async setReadOnly(readOnly: boolean): Promise<void> {
    this.readOnlyCache = { value: readOnly, at: Date.now() };
    for (const v of this.viewerSockets()) this.sendJson(v, { type: "read_only", read_only: readOnly });
    this.pushState();
  }

  // Opening a viewer and a viewer's messages run one after the other, in order: a release must
  // never overtake the read-only check of the press before it (that check waits for D1), and two
  // viewers opening at once must not both see "no viewer" while the old one is being closed.
  private screenChain: Promise<unknown> = Promise.resolve();

  private screenOp<T>(fn: () => Promise<T>): Promise<T> {
    const next = this.screenChain.then(fn);
    this.screenChain = next.catch(() => {});
    return next;
  }

  private handleViewerMessage(ws: WebSocket, att: Attachment, message: string | ArrayBuffer): Promise<void> {
    return this.screenOp(() => this.viewerMessage(ws, att, message));
  }

  private async viewerMessage(ws: WebSocket, att: Attachment, message: string | ArrayBuffer): Promise<void> {
    if (typeof message !== "string" || message.length > 4096 || !att.viewer?.sid) return;
    let msg: Record<string, unknown>;
    try {
      msg = JSON.parse(message);
    } catch {
      return;
    }
    if (msg.type === "close") {
      await this.viewerGone(ws, "closed by the viewer");
      this.closeWith(ws, 1000, "bye");
      return;
    }
    if (msg.type !== "input") return;
    const screen = await this.remoteScreen();
    const input = screen ? screenInput(msg, screen) : null;
    if (!input) {
      this.sendJson(ws, { type: "error", message: "not a tap on the screen" });
      return;
    }
    // a read-only device can be watched, not operated: every input event is checked (the flag is
    // read fresh when a touch starts, else at most a second old)
    if (await this.isReadOnly(att.deviceId, input.event === "down")) {
      if (input.event === "down") this.sendJson(ws, { type: "refused", reason: "the device is read-only: its screen can be watched, not operated" });
      return;
    }
    const dev = this.activeSocket();
    if (dev) this.sendJson(dev, { type: "screen_input", sid: att.viewer.sid, event: input.event, x: input.x, y: input.y });
  }

  private viewerFor(sid: unknown): WebSocket | null {
    if (typeof sid !== "number") return null;
    return this.viewerSockets().find((v) => (v.deserializeAttachment() as Attachment).viewer?.sid === sid) ?? null;
  }

  private forwardScreenData(dev: WebSocket, buf: ArrayBuffer): void {
    const frame = parseScreenFrame(buf);
    if (!frame) {
      this.sendJson(dev, { type: "error", code: "bad_message", message: "unknown binary frame (remote screen data starts with 0x01)" });
      return;
    }
    const viewer = this.viewerFor(frame.sid);
    if (!viewer) {
      // late frames after a close, or a stream nobody watches: ask the device once to stop it
      if (!this.strayStreams.has(frame.sid)) {
        this.strayStreams.add(frame.sid);
        this.sendJson(dev, { type: "screen_close", sid: frame.sid });
      }
      return;
    }
    const st = this.screenStats.get(frame.sid);
    if (st) {
      st.frames++;
      st.bytes += frame.payload.byteLength;
    }
    try {
      viewer.send(frame.payload);
    } catch {
      /* viewer gone */
    }
  }

  private handleScreenMessage(dev: WebSocket, msg: Record<string, unknown>): void {
    const viewer = this.viewerFor(msg.sid);
    if (!viewer) return;
    if (msg.type === "screen_info") {
      const w = msg.width, h = msg.height;
      this.sendJson(viewer, { type: "info", width: typeof w === "number" ? w : undefined, height: typeof h === "number" ? h : undefined });
      return;
    }
    const reason = typeof msg.reason === "string" ? msg.reason.slice(0, 200) : "the device closed the remote screen";
    this.sendJson(viewer, { type: "closed", reason });
    void this.viewerGone(viewer, "closed by the device: " + reason, false).then(() => this.closeWith(viewer, 1000, "closed by the device"));
  }

  /** Ends a viewer's session once: the device stops its stream, the audit log gets the summary. */
  private async viewerGone(ws: WebSocket, why: string, tellDevice = true): Promise<void> {
    const att = ws.deserializeAttachment() as Attachment | null;
    const v = att?.viewer;
    if (!att || !v?.sid) return;
    const sid = v.sid;
    v.sid = 0;
    try {
      ws.serializeAttachment(att);
    } catch {
      /* closed */
    }
    const dev = this.activeSocket();
    if (dev && tellDevice) this.sendJson(dev, { type: "screen_close", sid });
    const st = this.screenStats.get(sid);
    this.screenStats.delete(sid);
    const seconds = Math.round((Date.now() - v.openedAt) / 1000);
    await this.auditScreen(v.login, att.deviceId, { event: "close", why, seconds, frames: st?.frames ?? null, bytes: st?.bytes ?? null }, true, null, Date.now() - v.openedAt);
  }

  private async auditScreen(login: string, deviceId: string, args: Record<string, unknown>, ok: boolean, error: string | null, ms: number): Promise<void> {
    try {
      await db.writeAudit(this.env.DB, { caller: `dashboard:${login}`, tool: "dashboard", device_id: deviceId, action: "remote_screen", args: JSON.stringify(args), ok, error, duration_ms: ms });
    } catch (e) {
      console.error("audit write failed", e);
    }
  }

  private activeSocket(): WebSocket | null {
    const now = Date.now();
    for (const ws of this.deviceSockets()) {
      const att = ws.deserializeAttachment() as Attachment | null;
      if (!att?.welcomed || ws.readyState !== WebSocket.OPEN) continue;
      if (now - this.lastTraffic(ws, att) > OFFLINE_AFTER_S * 1000) continue;
      return ws;
    }
    return null;
  }

  private lastTraffic(ws: WebSocket, att: Attachment): number {
    const auto = this.ctx.getWebSocketAutoResponseTimestamp(ws);
    return Math.max(att.lastRx, auto ? auto.getTime() : 0);
  }

  private sendJson(ws: WebSocket, msg: Record<string, unknown>): void {
    try {
      ws.send(JSON.stringify(msg));
    } catch {
      /* closed */
    }
  }

  private closeWith(ws: WebSocket, code: number, reason: string, errorCode?: string): void {
    if (errorCode) this.sendJson(ws, { type: "error", code: errorCode, message: reason });
    try {
      ws.close(code, reason.slice(0, 120));
    } catch {
      /* already closed */
    }
  }

  private async scheduleAlarm(at: number): Promise<void> {
    const cur = await this.ctx.storage.getAlarm();
    if (cur === null || cur > at) await this.ctx.storage.setAlarm(at);
  }
}
