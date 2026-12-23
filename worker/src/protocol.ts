// benchlink protocol v1: shared constants and pure helpers (see docs/PROTOCOL.md).
// Everything here is free of Cloudflare APIs so it can be unit-tested in Node.

export const PROTOCOL_VERSION = 1;
export const PING_FRAME = '{"type":"ping"}';
export const PONG_FRAME = '{"type":"pong"}';
export const PING_INTERVAL_S = 20;
export const OFFLINE_AFTER_S = 60;
export const HELLO_TIMEOUT_MS = 10_000;
export const MAX_FRAME_BYTES = 256 * 1024;
export const CHUNK_BYTES = 48 * 1024;
export const MAX_MANIFEST_BYTES = 64 * 1024;
export const MAX_REASSEMBLED_BYTES = 16 * 1024 * 1024;
export const MAX_EVENT_BYTES = 8 * 1024;
export const MAX_EVENTS = 100;

export const DEFAULT_TIMEOUT_MS = 30_000;
export const MAX_TIMEOUT_MS = 300_000;
export const QUEUE_WAIT_MS = 60_000;
/** Requests of `concurrent` actions that a device gets at the same time, beside the one from the queue. */
export const MAX_CONCURRENT = 2;
export const ESTOP_TIMEOUT_MS = 10_000;

// Limits for what is handed to the model.
export const MAX_TEXT_CHARS = 200_000;
export const MAX_IMAGE_BYTES = 5 * 1024 * 1024;
export const MAX_AUDIO_BYTES = 5 * 1024 * 1024;

export const CLOSE = {
  NORMAL: 1000,
  PROTOCOL: 4400,
  UNAUTHORIZED: 4401,
  REVOKED: 4403,
  TIMEOUT: 4408,
  REPLACED: 4409,
  TOO_LARGE: 4413,
} as const;

export const DEVICE_ID_RE = /^[a-z0-9][a-z0-9_-]{0,63}$/;
export const ACTION_NAME_RE = /^[a-z][a-z0-9_]{0,63}$/;

// ---------------------------------------------------------------------------------------------
// Types (JSON-only, so they can cross Durable Object RPC)

export type JsonValue = string | number | boolean | null | JsonValue[] | { [k: string]: JsonValue };

export type ContentItem =
  | { type: "text"; text: string }
  | { type: "json"; data: JsonValue }
  | { type: "image"; mime_type: string; data: string }
  | { type: "audio"; mime_type: string; data: string }
  /** A whole file (base64) with its name: a download in the dashboard; an AI agent gets its first lines. */
  | { type: "file"; name: string; mime_type: string; data: string }
  /** A piece of a file for the dashboard (base64): never for AI agents, never kept in the history. */
  | { type: "data"; mime_type: string; data: string };

/** Audio a device may return (a recording, e.g. a phone's microphone); anything else is dropped. */
export const AUDIO_TYPES = new Set(["audio/wav", "audio/mpeg", "audio/ogg", "audio/webm", "audio/mp4", "audio/aac", "audio/flac"]);

/**
 * Who may run an action (PROTOCOL.md section 3.1). Enforced by the hub.
 * - normal: Claude (MCP) and the dashboard
 * - explicit: only with an explicit confirmation (MCP: `confirm: true`; dashboard: a confirm prompt)
 * - dashboard: only a person in the dashboard
 * - none: nobody through benchlink (listed for information)
 */
export type Access = "normal" | "explicit" | "dashboard" | "none";
export const ACCESS_LEVELS: readonly Access[] = ["normal", "explicit", "dashboard", "none"];

/** Dashboard rendering hints (optional, ignored by everything else). */
export interface UiHints {
  group?: string;
  widget?: string;
  unit?: string;
  label?: string;
  order?: number;
}

export interface ActionSpec {
  name: string;
  description: string;
  input_schema: JsonSchema;
  mutating: boolean;
  /** Missing means "normal" (manifests from older agents). */
  access?: Access;
  /** The loosest level the owner may set in the dashboard (e.g. a camera: "explicit" by default,
   *  "normal" allowed). Without it, the owner can only make an action stricter. */
  access_min?: Access;
  /** Set when the owner changed the level: the device's own level. */
  access_default?: Access;
  /** The dashboard asks before running it. */
  confirm?: boolean;
  /** A reading action that the dashboard runs first with the same arguments: its text is in the question. */
  check_action?: string;
  /** Keep the results in the measurement history although the action is mutating (e.g. a
   *  measurement that also changes the instrument's display). */
  history?: boolean;
  /** The device runs it beside another action (a long wait, a status): sent at once, outside the queue. */
  concurrent?: boolean;
  /** For testing or service, not everyday use: AI agents get only its name at first, the dashboard keeps it folded. */
  advanced?: boolean;
  /** What the action uses (camera, microphone, sensors, location): the owner sets access per category. */
  category?: string;
  /** Arguments that make it use another category too (argument -> category): see withUses. */
  uses?: Record<string, string>;
  ui?: UiHints;
}

/** An action category: a short lowercase name. */
export const CATEGORY_RE = /^[a-z][a-z0-9_]{0,31}$/;

export interface TelemetryChannel {
  name: string;
  unit?: string;
  label?: string;
}

export interface Manifest {
  vendor: string;
  model: string;
  kind: string;
  description: string;
  supports_scpi: boolean;
  actions: ActionSpec[];
  traits?: string[];
  telemetry?: TelemetryChannel[];
  /** The device can stream its screen to the dashboard and take taps (PROTOCOL.md section 3.11). */
  remote_screen?: RemoteScreen;
  /** The device's own page in its network, as a link in the dashboard (PROTOCOL.md section 3.1). */
  local_url?: string;
  /** false: the device switches nothing (sensors, a microphone, a webcam), so it gets no STOP button. */
  outputs?: false;
}

export interface RemoteScreen {
  codec: "h264";
  width: number;
  height: number;
}

export interface JsonSchema {
  type?: string;
  properties?: Record<string, JsonSchema>;
  required?: string[];
  additionalProperties?: boolean | JsonSchema;
  enum?: JsonValue[];
  minimum?: number;
  maximum?: number;
  maxLength?: number;
  default?: JsonValue;
  description?: string;
  [k: string]: JsonValue | JsonSchema | JsonSchema[] | Record<string, JsonSchema> | undefined;
}

export interface DeviceResult {
  ok: boolean;
  content: ContentItem[];
  error?: string;
  duration_ms: number;
}

export const SCPI_ACTION: ActionSpec = {
  name: "scpi",
  description: "Raw SCPI pass-through. Queries (header ending in '?') return the instrument's answer.",
  input_schema: {
    type: "object",
    properties: { command: { type: "string", maxLength: 4096 } },
    required: ["command"],
    additionalProperties: false,
  },
  mutating: true, // decided per command, see isQuery()
};

// ---------------------------------------------------------------------------------------------
// Parsing

export class ProtocolError extends Error {
  constructor(
    public code: string,
    message: string,
  ) {
    super(message);
  }
}

export function parseFrame(frame: string): Record<string, unknown> & { type: string } {
  let msg: unknown;
  try {
    msg = JSON.parse(frame);
  } catch {
    throw new ProtocolError("bad_message", "frame is not valid JSON");
  }
  if (!msg || typeof msg !== "object" || Array.isArray(msg) || typeof (msg as any).type !== "string") {
    throw new ProtocolError("bad_message", "message must be a JSON object with a string 'type'");
  }
  return msg as Record<string, unknown> & { type: string };
}

function str(v: unknown, max = 1000): string {
  return typeof v === "string" ? v.slice(0, max) : "";
}

/** Validate and normalize a manifest from a hello message. Throws ProtocolError. */
/** A plain http or https address without a user name or password; anything else is dropped. */
export function localUrl(v: unknown): string | null {
  if (typeof v !== "string" || v.length > 200 || !/^https?:\/\/[^\s/]/i.test(v)) return null;
  try {
    const u = new URL(v);
    return (u.protocol === "http:" || u.protocol === "https:") && !u.username && !u.password ? u.href : null;
  } catch {
    return null;
  }
}

export function validateManifest(raw: unknown): Manifest {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    throw new ProtocolError("bad_message", "manifest must be an object");
  }
  const size = new TextEncoder().encode(JSON.stringify(raw)).length;
  if (size > MAX_MANIFEST_BYTES) throw new ProtocolError("too_large", `manifest is ${size} bytes (max ${MAX_MANIFEST_BYTES})`);
  const m = raw as Record<string, unknown>;
  if (!Array.isArray(m.actions)) throw new ProtocolError("bad_message", "manifest.actions must be an array");
  const seen = new Set<string>();
  const actions: ActionSpec[] = [];
  for (const a of m.actions as unknown[]) {
    if (!a || typeof a !== "object") throw new ProtocolError("bad_message", "manifest action must be an object");
    const act = a as Record<string, unknown>;
    // Not truncated: a longer name is invalid (max 64 characters, PROTOCOL.md 3.1).
    const name = typeof act.name === "string" ? act.name : "";
    if (!ACTION_NAME_RE.test(name)) throw new ProtocolError("bad_message", `invalid action name ${JSON.stringify(act.name)}`);
    if (seen.has(name)) throw new ProtocolError("bad_message", `duplicate action ${name}`);
    seen.add(name);
    if (name === "scpi") continue; // reserved, provided by the hub when supports_scpi
    const schema = act.input_schema && typeof act.input_schema === "object" ? (act.input_schema as JsonSchema) : { type: "object" };
    const spec: ActionSpec = { name, description: str(act.description, 2000), input_schema: schema, mutating: act.mutating === true };
    // emergency_stop is always allowed: the safe state must never be locked away.
    const access = name === "emergency_stop" ? "normal" : normalizeAccess(act.access);
    if (access !== "normal") spec.access = access;
    // only a known level that is looser than the default: anything else is ignored
    if (name !== "emergency_stop" && (ACCESS_LEVELS as readonly unknown[]).includes(act.access_min)) {
      const lo = act.access_min as Access;
      if (accessRank(lo) < accessRank(access)) spec.access_min = lo;
    }
    if (act.confirm === true) spec.confirm = true;
    if (act.history === true) spec.history = true;
    if (act.concurrent === true && name !== "emergency_stop") spec.concurrent = true; // a stop always goes out at once
    if (act.advanced === true && name !== "emergency_stop") spec.advanced = true;
    // emergency_stop belongs to no category: it is always allowed
    if (name !== "emergency_stop" && typeof act.category === "string" && CATEGORY_RE.test(act.category)) spec.category = act.category;
    if (name !== "emergency_stop" && act.uses && typeof act.uses === "object" && !Array.isArray(act.uses)) {
      const uses = Object.entries(act.uses).filter((e): e is [string, string] => typeof e[1] === "string" && CATEGORY_RE.test(e[1])).slice(0, 16);
      if (uses.length) spec.uses = Object.fromEntries(uses);
    }
    const ui = sanitizeUi(act.ui);
    if (ui) spec.ui = ui;
    actions.push(spec);
  }
  // the check must exist and change nothing: anything else is left out
  const checks = new Map((m.actions as Record<string, unknown>[]).map((a) => [a?.name, a?.check_action]));
  for (const spec of actions) {
    const check = checks.get(spec.name);
    if (spec.name !== "emergency_stop" && check !== spec.name && actions.some((a) => a.name === check && !a.mutating)) spec.check_action = check as string;
  }
  if (!seen.has("emergency_stop")) throw new ProtocolError("bad_message", "manifest must include the action 'emergency_stop'");
  const manifest: Manifest = {
    vendor: str(m.vendor, 100),
    model: str(m.model, 100),
    kind: str(m.kind, 50) || "generic",
    description: str(m.description, 2000),
    supports_scpi: m.supports_scpi === true,
    actions,
  };
  if (Array.isArray(m.traits)) {
    const traits = m.traits.filter((t): t is string => typeof t === "string" && TRAIT_RE.test(t)).slice(0, 32);
    if (traits.length) manifest.traits = [...new Set(traits)];
  }
  if (Array.isArray(m.telemetry)) {
    const chans: TelemetryChannel[] = [];
    for (const c of m.telemetry.slice(0, MAX_TELEMETRY_CHANNELS)) {
      if (!c || typeof c !== "object") continue;
      const ch = c as Record<string, unknown>;
      if (typeof ch.name !== "string" || !CHANNEL_RE.test(ch.name)) continue;
      const out: TelemetryChannel = { name: ch.name };
      if (typeof ch.unit === "string" && ch.unit) out.unit = ch.unit.slice(0, 20);
      if (typeof ch.label === "string" && ch.label) out.label = ch.label.slice(0, 100);
      chans.push(out);
    }
    if (chans.length) manifest.telemetry = chans;
  }
  if (m.outputs === false) manifest.outputs = false;
  const local = localUrl(m.local_url);
  if (local) manifest.local_url = local;
  const rs = m.remote_screen as Record<string, unknown> | undefined;
  if (rs && typeof rs === "object" && rs.codec === "h264" && isScreenSize(rs.width) && isScreenSize(rs.height)) {
    manifest.remote_screen = { codec: "h264", width: rs.width as number, height: rs.height as number };
  }
  return manifest;
}

// -- remote screen (PROTOCOL.md section 3.11) ------------------------------------------------------

const isScreenSize = (v: unknown) => typeof v === "number" && Number.isInteger(v) && v >= 16 && v <= 8192;
/** First byte of a binary frame with screen data; then the stream id (uint16, big-endian), then H.264. */
export const SCREEN_DATA = 0x01;
export const SCREEN_HEADER_BYTES = 3;
/** One viewing session lasts at most this long; the viewer can open a new one. */
export const SCREEN_MAX_SESSION_MS = 30 * 60_000;

/** A binary frame from the device: the stream id and the H.264 bytes, or null if it is not one. */
export function parseScreenFrame(buf: ArrayBuffer): { sid: number; payload: Uint8Array } | null {
  if (buf.byteLength <= SCREEN_HEADER_BYTES) return null;
  const b = new Uint8Array(buf);
  if (b[0] !== SCREEN_DATA) return null;
  return { sid: (b[1] << 8) | b[2], payload: b.subarray(SCREEN_HEADER_BYTES) };
}

export type ScreenEvent = "down" | "move" | "up";
/** A tap from the viewer, checked: a known event and a point on the screen. */
export function screenInput(raw: unknown, screen: RemoteScreen): { event: ScreenEvent; x: number; y: number } | null {
  if (!raw || typeof raw !== "object") return null;
  const m = raw as Record<string, unknown>;
  if (m.event !== "down" && m.event !== "move" && m.event !== "up") return null;
  const x = m.x, y = m.y;
  if (typeof x !== "number" || typeof y !== "number" || !Number.isFinite(x) || !Number.isFinite(y)) return null;
  if (x < 0 || y < 0 || x > screen.width || y > screen.height) return null;
  return { event: m.event, x: Math.round(x), y: Math.round(y) };
}

export const TRAIT_RE = /^[a-z][a-z0-9_]{0,40}\/[0-9]{1,3}$/;

/** normal < explicit < dashboard < none */
export function accessRank(a: Access): number {
  return ACCESS_LEVELS.indexOf(a);
}

/** The loosest level the owner may choose for an action. */
export function accessFloor(spec: ActionSpec): Access {
  return spec.access_min ?? spec.access ?? "normal";
}

/** Why the owner may not set this level, or null. emergency_stop always stays "normal". */
export function accessOverrideError(spec: ActionSpec, access: unknown): string | null {
  if (spec.name === "emergency_stop") return "emergency_stop is always allowed";
  if (!(ACCESS_LEVELS as readonly unknown[]).includes(access)) return `unknown access level ${JSON.stringify(access)}`;
  const floor = accessFloor(spec);
  if (accessRank(access as Access) < accessRank(floor)) return `'${spec.name}' cannot be set looser than '${floor}' (the device allows no less)`;
  return null;
}

/** The action as the owner configured it: an override within the device's limits, else as declared. */
export function withAccessOverride(spec: ActionSpec, override: Access | undefined): ActionSpec {
  if (!override || accessOverrideError(spec, override)) return spec;
  const declared = spec.access ?? "normal";
  if (override === declared) return spec;
  const out: ActionSpec = { ...spec, access_default: declared };
  if (override === "normal") delete out.access;
  else out.access = override;
  return out;
}

/**
 * The "category" of everything that has none: an instrument's own actions and its raw SCPI, so an
 * instrument gets one choice too (docs/DEVICE_MODEL.md section 4). No device can use this name.
 */
export const REST = "*";

/**
 * The per-action overrides after the owner set a whole category to [access] (null: back to the
 * device's own levels). Each action of the category gets that level as far as it allows: never
 * looser than its access_min, so "free" on a camera frees the picture but not an action the device
 * keeps stricter. emergency_stop is in no category.
 *
 * For REST, "explicit" (ask first) is for what changes the instrument, and for what the device itself
 * declares explicit (a camera's picture); reading it stays free. Its raw SCPI follows the same choice, kept under the name "scpi" (scpiAccessError).
 */
export function categoryOverrides(actions: ActionSpec[], category: string, access: Access | null, overrides: Record<string, Access>): Record<string, Access> {
  const out = { ...overrides };
  if (category === REST) {
    if (access === null || access === "normal") delete out.scpi;
    else out.scpi = access;
  }
  for (const a of actions) {
    if ((a.category ?? REST) !== category || a.name === "emergency_stop") continue;
    const declared = a.access_default ?? a.access ?? "normal";
    if (access === null || (category === REST && access === "explicit" && !a.mutating && declared === "normal")) { delete out[a.name]; continue; }
    const floor = accessFloor({ ...a, access: declared });
    const want = accessRank(access) < accessRank(floor) ? floor : access;
    // the loosest level it allows is what it has without a choice (manifestWithOverrides)
    if (want === floor) delete out[a.name];
    else out[a.name] = want;
  }
  return out;
}

/** A short fingerprint of a text (FNV-1a, 32 bit): tells whether it changed, not a checksum to trust. */
export function textHash(text: string): string {
  let h = 0x811c9dc5;
  for (let i = 0; i < text.length; i++) h = Math.imul(h ^ text.charCodeAt(i), 0x01000193);
  return (h >>> 0).toString(16).padStart(8, "0");
}

/** The categories of a manifest's actions, in the order they first appear. */
export function categoriesOf(m: Manifest | null): string[] {
  return [...new Set((m?.actions ?? []).map((a) => a.category).filter((c): c is string => !!c))];
}

/** Whether the owner can set this category's access on the device (REST: it has actions without one, or raw SCPI). */
export function hasCategory(m: Manifest, category: string): boolean {
  if (category !== REST) return categoriesOf(m).includes(category);
  return m.supports_scpi || m.actions.some((a) => !a.category && a.name !== "emergency_stop");
}

/**
 * Whether AI agents may read a telemetry channel: it follows the choice for what it comes from. A
 * channel names no category itself: a phone's "sound." channels are the microphone's, its others the
 * sensors'; an instrument's follow its one choice. "Ask first" withholds a phone's (there is no
 * confirm for telemetry), while reading an instrument stays free. A choice counts also while the phone
 * does not share the feature: what it recorded before stays withheld.
 */
export function agentMayRead(m: Manifest | null, chosen: Record<string, Access>, channel: string): boolean {
  const cats = categoriesOf(m);
  const has = (c: string) => cats.includes(c) || c in chosen;
  const cat = channel.startsWith("sound.") && has("microphone") ? "microphone" : has("sensors") ? "sensors" : cats.length === 1 ? cats[0] : REST;
  const a = chosen[cat] ?? "normal";
  return a === "normal" || (a === "explicit" && cat === REST);
}

/**
 * Whether AI agents may read one of a device's events. An event about a telemetry channel
 * ("out_of_range:tilt.pitch", with the value in it) follows that channel; the others are withheld
 * where the owner lets AI agents use nothing of the device.
 */
export function agentMayReadEvent(m: Manifest | null, chosen: Record<string, Access>, name: string): boolean {
  const ch = /^(?:in|out_of)_range:(.+)$/.exec(name);
  if (ch) return agentMayRead(m, chosen, ch[1]);
  const no = (c: string) => chosen[c] === "dashboard" || chosen[c] === "none";
  const cats = categoriesOf(m);
  // beside categories, REST counts only where there is something in it to choose (not for get_info alone)
  const rest = !m || !cats.length || m.supports_scpi || m.actions.some((a) => !a.category && a.mutating && a.name !== "emergency_stop" && accessRank(accessFloor(a)) < accessRank("dashboard"));
  return !no(REST) && ![...cats, ...(rest ? [REST] : [])].every(no);
}

/** Whether AI agents may read anything of the device's events: its general ones, or those about a channel left to them. */
export function agentMayReadSomeEvents(m: Manifest | null, chosen: Record<string, Access>): boolean {
  return agentMayReadEvent(m, chosen, "") || (m?.telemetry ?? []).some((c) => agentMayRead(m, chosen, c.name));
}

/** Null if the caller may send this raw SCPI, else why not. [access]: the owner's choice for the instrument. */
export function scpiAccessError(access: Access | undefined, query: boolean, source: CallSource, confirmed: boolean): string | null {
  if (!access || access === "normal") return null;
  if (access === "none") return "raw SCPI is switched off for this device (access: none)";
  if (source === "dashboard") return null;
  if (access === "dashboard") return "the owner does not let AI agents use this device (access: dashboard). Ask the user to do it in the benchlink dashboard.";
  if (query || confirmed) return null;
  return "SCPI commands that change this device are protected (access: explicit); queries are free. Send it only if the user explicitly asked for exactly this change, then repeat the call with confirm: true.";
}

/**
 * The manifest as AI agents and the dashboard see it (docs/DEVICE_MODEL.md section 4): the owner's
 * choice where one is set, else the loosest level the device allows (its access_min): AI agents are
 * free by default, also with the camera and the microphone; what the device keeps stricter stays.
 */
export function manifestWithOverrides(m: Manifest, overrides: Record<string, Access> | undefined): Manifest {
  return { ...m, actions: m.actions.map((a) => effectiveAction(a, overrides?.[a.name])) };
}

/**
 * One action as AI agents and the dashboard see it: the owner's choice (marked with access_default,
 * the device's declared level, also where the choice equals it) or, without one, the loosest level
 * the device allows.
 */
export function effectiveAction(a: ActionSpec, chosen: Access | undefined): ActionSpec {
  if (chosen && !accessOverrideError(a, chosen)) {
    const out = withAccessOverride(a, chosen);
    return out.access_default ? out : { ...out, access_default: a.access ?? "normal" };
  }
  const floor = accessFloor(a);
  if (floor === (a.access ?? "normal")) return a;
  const out: ActionSpec = { ...a };
  if (floor === "normal") delete out.access;
  else out.access = floor;
  return out;
}

/**
 * Unknown access values fall back to "dashboard": a newer level this hub does not know may be
 * stricter than "normal", so Claude is refused while a person can still use the action.
 * "any" was the name of "normal" in an early draft of the roadmap.
 */
export function normalizeAccess(v: unknown): Access {
  if (v === undefined || v === null || v === "any") return "normal";
  return (ACCESS_LEVELS as readonly unknown[]).includes(v) ? (v as Access) : "dashboard";
}

function sanitizeUi(raw: unknown): UiHints | undefined {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return undefined;
  const u = raw as Record<string, unknown>;
  const out: UiHints = {};
  if (typeof u.group === "string" && u.group) out.group = u.group.slice(0, 50);
  if (typeof u.widget === "string" && u.widget) out.widget = u.widget.slice(0, 20);
  if (typeof u.unit === "string" && u.unit) out.unit = u.unit.slice(0, 20);
  if (typeof u.label === "string" && u.label) out.label = u.label.slice(0, 100);
  if (typeof u.order === "number" && Number.isFinite(u.order)) out.order = u.order;
  return Object.keys(out).length ? out : undefined;
}

export type CallSource = "mcp" | "dashboard";

/** Who sent a request, for the device's own activity list (docs/PROTOCOL.md section 3.4). */
export interface RequestBy {
  source: CallSource;
  user?: string;
  client?: string;
}

/** The request's `by` from a call: the source, the person's login, the AI agent's name. */
export function requestBy(input: { source: CallSource; caller: string; client?: string | null }): RequestBy {
  const user = input.caller.startsWith("dashboard:") ? input.caller.slice("dashboard:".length) : input.caller;
  const by: RequestBy = { source: input.source };
  if (user && user !== "unknown") by.user = user.slice(0, 100);
  if (input.source === "mcp" && input.client) by.client = input.client.slice(0, 100);
  return by;
}

/**
 * The action as strict as everything this call uses: an argument named in its `uses` that is true (or
 * true by its default) also needs that category's choice, e.g. a session with audio the microphone's.
 * [m] is the manifest with the owner's choices. A category counts as strict as its strictest action
 * among those the device lets the owner free; one without such an action adds nothing.
 */
export function withUses(m: Manifest, spec: ActionSpec, args: unknown): ActionSpec {
  let access = spec.access ?? "normal";
  const given = args && typeof args === "object" ? (args as Record<string, unknown>) : {};
  for (const [arg, category] of Object.entries(spec.uses ?? {})) {
    const value = Object.hasOwn(given, arg) ? given[arg] : spec.input_schema.properties?.[arg]?.default;
    if (!value) continue;
    for (const a of m.actions) {
      if (a.category !== category || accessFloor({ ...a, access: a.access_default ?? a.access }) !== "normal") continue;
      if (accessRank(a.access ?? "normal") > accessRank(access)) access = a.access!;
    }
  }
  return access === (spec.access ?? "normal") ? spec : { ...spec, access };
}

/** Null if the caller may run the action, else the reason it is refused. */
export function accessError(spec: ActionSpec, source: CallSource, confirmed: boolean): string | null {
  const access = spec.access ?? "normal";
  if (access === "normal") return null;
  if (access === "none") return `action '${spec.name}' cannot be run through benchlink (access: none); it is only available on the device itself`;
  // a person in the dashboard has everything the device offers (docs/DEVICE_MODEL.md section 4)
  if (source === "dashboard") return null;
  if (access === "dashboard" && source === "mcp") {
    return `action '${spec.name}' may only be run by a person in the benchlink dashboard (access: dashboard). Ask the user to do it there.`;
  }
  if (access === "explicit" && !confirmed) {
    return source === "mcp"
      ? `action '${spec.name}' is protected (access: explicit). Run it only if the user explicitly asked for exactly this change, then repeat the call with confirm: true.`
      : `action '${spec.name}' needs an explicit confirmation`;
  }
  return null;
}

// ---------------------------------------------------------------------------------------------
// Events and telemetry (PROTOCOL.md sections 3.9 and 3.10)

export type EventLevel = "info" | "warning" | "alarm";

export function normalizeLevel(v: unknown): EventLevel {
  return v === "warning" || v === "alarm" ? v : "info";
}

export const CHANNEL_RE = /^[A-Za-z0-9_.:-]{1,64}$/;
export const MAX_TELEMETRY_CHANNELS = 32;
export const MAX_TELEMETRY_SAMPLES = 600;
/** Device clocks further off than this are corrected to the hub's receive time. */
export const MAX_CLOCK_SKEW_MS = 5 * 60_000;

/** One sample: time (Unix ms, hub-corrected) and channel values. */
export interface TelemetrySample {
  t: number;
  v: Record<string, number | null>;
}

function sampleValues(raw: unknown): Record<string, number | null> {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) throw new ProtocolError("bad_message", "telemetry values must be an object");
  const out: Record<string, number | null> = {};
  let n = 0;
  for (const [k, v] of Object.entries(raw as Record<string, unknown>)) {
    if (!CHANNEL_RE.test(k)) throw new ProtocolError("bad_message", `invalid telemetry channel name ${JSON.stringify(k)}`);
    if (++n > MAX_TELEMETRY_CHANNELS) throw new ProtocolError("too_large", `more than ${MAX_TELEMETRY_CHANNELS} telemetry channels`);
    if (v === null || (typeof v === "number" && Number.isFinite(v))) out[k] = v;
    else if (typeof v === "boolean") out[k] = v ? 1 : 0;
    else throw new ProtocolError("bad_message", `telemetry value of '${k}' must be a number, boolean or null`);
  }
  return out;
}

/**
 * Parse a telemetry message: either one sample ({t?, values}) or a batch ({samples: [{t, values}]}).
 * `t` is Unix time in seconds. A single sample without `t` gets the receive time. If the newest
 * sample is more than MAX_CLOCK_SKEW_MS away from the receive time, the device clock is wrong and all
 * samples are shifted so that the newest one gets the receive time.
 */
export function parseTelemetry(msg: Record<string, unknown>, nowMs: number): TelemetrySample[] {
  let samples: TelemetrySample[];
  if (Array.isArray(msg.samples)) {
    if (msg.samples.length === 0) return [];
    if (msg.samples.length > MAX_TELEMETRY_SAMPLES) throw new ProtocolError("too_large", `more than ${MAX_TELEMETRY_SAMPLES} samples in one message`);
    samples = msg.samples.map((s) => {
      if (!s || typeof s !== "object") throw new ProtocolError("bad_message", "telemetry sample must be an object");
      const r = s as Record<string, unknown>;
      if (typeof r.t !== "number" || !Number.isFinite(r.t)) throw new ProtocolError("bad_message", "every sample in a batch needs a numeric t (Unix seconds)");
      return { t: r.t * 1000, v: sampleValues(r.values) };
    });
  } else {
    const t = typeof msg.t === "number" && Number.isFinite(msg.t) ? msg.t * 1000 : nowMs;
    samples = [{ t, v: sampleValues(msg.values) }];
  }
  samples.sort((a, b) => a.t - b.t);
  const skew = nowMs - samples[samples.length - 1].t;
  if (Math.abs(skew) > MAX_CLOCK_SKEW_MS) for (const s of samples) s.t += skew;
  for (const s of samples) s.t = Math.round(s.t);
  return samples;
}

export type TelemetrySeries =
  | { unit?: string; n: number; t_s: number[]; v: (number | null)[] }
  | { unit?: string; n: number; t0_s: number; bucket_s: number; v_min: (number | null)[]; v_max: (number | null)[]; v_mean: (number | null)[] };

export interface TelemetryResult {
  from: string;
  to: string;
  /** Times in each series are seconds since `from`. */
  channels: Record<string, TelemetrySeries>;
  latest: { t: string; values: Record<string, number | null> } | null;
}

const round = (x: number, digits = 6) => Number(x.toPrecision(digits));

type ChannelAgg = {
  raw: [number, number | null][] | null; // the samples while there are at most maxPoints
  n: number;
  mins: (number | null)[];
  maxs: (number | null)[];
  sums: number[];
  counts: number[];
};

/**
 * Builds the compact series of summarizeTelemetry() sample by sample, so memory is bounded by
 * channels x maxPoints however many samples the range holds: a channel keeps its raw samples until
 * it has more than maxPoints, then switches to min/max/mean buckets (fixed by from, to, maxPoints).
 */
export class TelemetryAggregator {
  private chans = new Map<string, ChannelAgg>();
  private only: Set<string> | null;
  readonly maxPoints: number;
  private bucketMs: number;

  constructor(
    private fromMs: number,
    private toMs: number,
    maxPoints: number,
    channels?: string[],
  ) {
    this.maxPoints = Math.max(2, Math.min(5000, Math.floor(maxPoints)));
    this.bucketMs = Math.max(1, (toMs - fromMs) / this.maxPoints);
    this.only = channels?.length ? new Set(channels) : null;
    for (const c of channels ?? []) this.chan(c);
  }

  private chan(name: string): ChannelAgg {
    let c = this.chans.get(name);
    if (!c) {
      c = { raw: [], n: 0, mins: [], maxs: [], sums: [], counts: [] };
      this.chans.set(name, c);
    }
    return c;
  }

  private bucket(c: ChannelAgg, t: number, v: number | null): void {
    if (v === null) return;
    const i = Math.min(this.maxPoints - 1, Math.floor((t - this.fromMs) / this.bucketMs));
    c.mins[i] = c.mins[i] == null ? v : Math.min(c.mins[i] as number, v);
    c.maxs[i] = c.maxs[i] == null ? v : Math.max(c.maxs[i] as number, v);
    c.sums[i] = (c.sums[i] ?? 0) + v;
    c.counts[i] = (c.counts[i] ?? 0) + 1;
  }

  add(sample: TelemetrySample): void {
    if (sample.t < this.fromMs || sample.t > this.toMs) return;
    for (const [name, v] of Object.entries(sample.v)) {
      if (this.only && !this.only.has(name)) continue;
      const c = this.chan(name);
      c.n++;
      if (c.raw) {
        c.raw.push([sample.t, v]);
        if (c.raw.length > this.maxPoints) {
          for (const [t, x] of c.raw) this.bucket(c, t, x);
          c.raw = null;
        }
      } else this.bucket(c, sample.t, v);
    }
  }

  result(units?: Record<string, string | undefined>): Record<string, TelemetrySeries> {
    const out: Record<string, TelemetrySeries> = {};
    const names = this.only ? [...this.chans.keys()] : [...this.chans.keys()].sort();
    for (const name of names) {
      const c = this.chans.get(name)!;
      const unit = units?.[name];
      if (c.raw) {
        const pts = c.raw.sort((a, b) => a[0] - b[0]);
        out[name] = { ...(unit ? { unit } : {}), n: c.n, t_s: pts.map(([t]) => round((t - this.fromMs) / 1000, 9)), v: pts.map(([, v]) => v) };
        continue;
      }
      const idx = Array.from({ length: this.maxPoints }, (_, i) => i);
      out[name] = {
        ...(unit ? { unit } : {}),
        n: c.n,
        t0_s: 0,
        bucket_s: round(this.bucketMs / 1000),
        v_min: idx.map((i) => c.mins[i] ?? null),
        v_max: idx.map((i) => c.maxs[i] ?? null),
        v_mean: idx.map((i) => (c.counts[i] ? round(c.sums[i] / c.counts[i]) : null)),
      };
    }
    return out;
  }
}

/**
 * Compact series per channel for [fromMs, toMs]: the samples themselves if there are at most
 * maxPoints, else min/max/mean per time bucket (maxPoints buckets), like get_waveform.
 */
export function summarizeTelemetry(
  samples: TelemetrySample[],
  opts: { fromMs: number; toMs: number; maxPoints: number; channels?: string[]; units?: Record<string, string | undefined> },
): TelemetryResult {
  const agg = new TelemetryAggregator(opts.fromMs, opts.toMs, opts.maxPoints, opts.channels);
  for (const s of samples) agg.add(s);
  const last = samples.length ? samples.reduce((a, b) => (b.t >= a.t ? b : a)) : null;
  return {
    from: new Date(opts.fromMs).toISOString(),
    to: new Date(opts.toMs).toISOString(),
    channels: agg.result(opts.units),
    latest: last ? { t: new Date(last.t).toISOString(), values: last.v } : null,
  };
}


// ---------------------------------------------------------------------------------------------
// SCPI query detection (read-only devices)

export function splitScpi(command: string): string[] {
  const parts: string[] = [];
  let cur = "";
  let quote: string | null = null;
  for (const ch of command) {
    if (quote) {
      cur += ch;
      if (ch === quote) quote = null;
    } else if (ch === '"' || ch === "'") {
      quote = ch;
      cur += ch;
    } else if (ch === ";") {
      parts.push(cur);
      cur = "";
    } else {
      cur += ch;
    }
  }
  parts.push(cur);
  return parts.map((p) => p.trim());
}

/** True if a quoted string in the command is never closed. */
function openQuote(command: string): boolean {
  let quote: string | null = null;
  for (const ch of command) {
    if (quote) { if (ch === quote) quote = null; }
    else if (ch === '"' || ch === "'") quote = ch;
  }
  return quote !== null;
}

/** True if every part of the command is a query (header ends with '?'). See PROTOCOL.md section 4. */
export function isQuery(command: string): boolean {
  const c = command.replace(/\n$/, "");
  if (!c.trim()) return false;
  // eslint-disable-next-line no-control-regex
  if (/[\x00-\x08\x0a-\x1f\x7f]/.test(c)) return false;
  // a quote that is never closed hides what follows it: an instrument may read ";:RUN" there as a command
  if (openQuote(c)) return false;
  const parts = splitScpi(c);
  if (parts.some((p) => !p)) return false;
  return parts.every((p) => p.split(/\s+/, 1)[0].endsWith("?"));
}

export function validateScpiCommand(command: unknown): string {
  if (typeof command !== "string" || !command.trim()) throw new ProtocolError("bad_args", "command must be a non-empty string");
  const c = command.replace(/\r?\n$/, "");
  if (c.length > 4096) throw new ProtocolError("bad_args", "command is too long");
  // eslint-disable-next-line no-control-regex
  if (/[\x00-\x08\x0a-\x1f\x7f]/.test(c)) throw new ProtocolError("bad_args", "command contains control characters");
  return c;
}

// ---------------------------------------------------------------------------------------------
// Argument validation (small JSON-schema subset: type, required, enum, min/max, maxLength)

function typeOk(type: string, v: unknown): boolean {
  switch (type) {
    case "string":
      return typeof v === "string";
    case "integer":
      return typeof v === "number" && Number.isInteger(v);
    case "number":
      return typeof v === "number" && Number.isFinite(v);
    case "boolean":
      return typeof v === "boolean";
    case "object":
      return !!v && typeof v === "object" && !Array.isArray(v);
    case "array":
      return Array.isArray(v);
    case "null":
      return v === null;
    default:
      return true;
  }
}

export function validateArgs(args: unknown, schema: JsonSchema): Record<string, unknown> {
  const a = args ?? {};
  if (!typeOk("object", a)) throw new ProtocolError("bad_args", "args must be an object");
  const obj = a as Record<string, unknown>;
  const props = schema.properties ?? {};
  for (const r of schema.required ?? []) {
    if (!(r in obj)) throw new ProtocolError("bad_args", `missing required argument '${r}'`);
  }
  if (schema.additionalProperties === false) {
    const extra = Object.keys(obj).filter((k) => !(k in props));
    if (extra.length) throw new ProtocolError("bad_args", `unknown argument(s): ${extra.join(", ")}`);
  }
  for (const [k, spec] of Object.entries(props)) {
    if (!(k in obj)) continue;
    const v = obj[k];
    if (spec.type && !typeOk(spec.type, v)) throw new ProtocolError("bad_args", `argument '${k}' must be ${spec.type}`);
    if (spec.enum) {
      const ok = spec.enum.some((e) => e === v || (typeof e === "string" && typeof v === "string" && e.toUpperCase() === v.toUpperCase()));
      if (!ok) throw new ProtocolError("bad_args", `argument '${k}' must be one of ${JSON.stringify(spec.enum)}`);
    }
    if (typeof v === "number") {
      if (spec.minimum !== undefined && v < spec.minimum) throw new ProtocolError("bad_args", `argument '${k}' must be >= ${spec.minimum}`);
      if (spec.maximum !== undefined && v > spec.maximum) throw new ProtocolError("bad_args", `argument '${k}' must be <= ${spec.maximum}`);
    }
    if (typeof v === "string" && spec.maxLength !== undefined && v.length > spec.maxLength) {
      throw new ProtocolError("bad_args", `argument '${k}' is too long`);
    }
  }
  return obj;
}

// ---------------------------------------------------------------------------------------------
// Responses and chunk reassembly

function b64ToBytes(b64: string): Uint8Array {
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

export function bytesToB64(bytes: Uint8Array): string {
  let s = "";
  const step = 0x8000;
  for (let i = 0; i < bytes.length; i += step) {
    s += String.fromCharCode(...bytes.subarray(i, i + step));
  }
  return btoa(s);
}

/** A file's name without anything that is a path or could hide what it is; "file" when nothing is left. */
export function fileName(raw: unknown): string {
  // eslint-disable-next-line no-control-regex
  const n = (typeof raw === "string" ? raw : "").replace(/[\u0000-\u001f\u007f\u200e\u200f\u202a-\u202e\u2066-\u2069]/g, "").replace(/[\\/:*?"<>|]/g, "_").replace(/^[.\s]+/, "").trim();
  return Array.from(n).slice(0, 100).join("") || "file";
}

/** What an AI agent sees of a file: name, type, size and, of a text, its first lines. */
const FILE_LINES = 30, FILE_CHARS = 4000;
function fileText(it: { name: string; mime_type: string; data: string }): string {
  const size = Math.floor((it.data.length * 3) / 4) - (it.data.endsWith("==") ? 2 : it.data.endsWith("=") ? 1 : 0);
  const head = `File ${JSON.stringify(it.name)} (${it.mime_type}, ${size} bytes)`;
  const whole = "a person can download the whole file in the dashboard";
  if (!/^text\/|[/+]json$|[/+]xml$/.test(it.mime_type)) return `[${head}: ${whole}]`;
  let start: string;
  try {
    // enough for the excerpt: a character has at most 4 bytes; a cut one at the end is dropped below
    start = new TextDecoder().decode(b64ToBytes(it.data.slice(0, Math.ceil((FILE_CHARS * 4 + 4) / 3) * 4)));
  } catch {
    return `[${head}: its content is not valid base64]`;
  }
  const lines = start.split("\n");
  let part = lines.slice(0, FILE_LINES).join("\n");
  if (part.length > FILE_CHARS) part = part.slice(0, FILE_CHARS);
  // everything was decoded and shown
  if (size <= FILE_CHARS * 4 && part.length === start.length) return `${head}, complete:\n${part}`;
  return `${head}. Only its beginning follows; ${whole}:\n${part}\n[… only the beginning of the file]`;
}

export function normalizeContent(raw: unknown): ContentItem[] {
  if (!Array.isArray(raw)) return [];
  const out: ContentItem[] = [];
  for (const it of raw) {
    if (!it || typeof it !== "object") continue;
    const i = it as Record<string, unknown>;
    if (i.type === "text" && typeof i.text === "string") out.push({ type: "text", text: i.text });
    else if (i.type === "json") out.push({ type: "json", data: (i.data ?? null) as JsonValue });
    else if (i.type === "image" && typeof i.data === "string") {
      out.push({ type: "image", mime_type: typeof i.mime_type === "string" ? i.mime_type : "image/png", data: i.data });
    } else if (i.type === "audio" && typeof i.data === "string") {
      const mime = typeof i.mime_type === "string" ? i.mime_type : "audio/wav";
      if (AUDIO_TYPES.has(mime)) out.push({ type: "audio", mime_type: mime, data: i.data });
    } else if (i.type === "file" && typeof i.data === "string") {
      const mime = typeof i.mime_type === "string" && /^[a-z]+\/[a-z0-9.+-]{1,80}$/.test(i.mime_type) ? i.mime_type : "application/octet-stream";
      out.push({ type: "file", name: fileName(i.name), mime_type: mime, data: i.data });
    } else if (i.type === "data" && typeof i.data === "string") {
      out.push({ type: "data", mime_type: "application/octet-stream", data: i.data });
    }
  }
  return out;
}

/** Collects the chunks of one chunked response (PROTOCOL.md section 3.6). */
export class ChunkAssembler {
  private parts: Uint8Array[] = [];
  private size = 0;
  readonly total: number;

  constructor(
    private head: Record<string, unknown>,
    private maxBytes = MAX_REASSEMBLED_BYTES,
  ) {
    const n = head.chunks;
    if (typeof n !== "number" || !Number.isInteger(n) || n < 1 || n > Math.ceil(maxBytes / 1024)) {
      throw new ProtocolError("bad_message", "invalid 'chunks' count");
    }
    const content = Array.isArray(head.content) ? head.content : [];
    const marked = content.filter((c: any) => c && c.chunked === true);
    if (marked.length !== 1) throw new ProtocolError("bad_message", "a chunked response must mark exactly one content item");
    this.total = n;
  }

  get received(): number {
    return this.parts.length;
  }

  /** Add a chunk; returns true when all chunks have arrived. */
  add(msg: Record<string, unknown>): boolean {
    if (msg.seq !== this.parts.length) throw new ProtocolError("bad_message", `expected chunk seq ${this.parts.length}, got ${msg.seq}`);
    if (typeof msg.data_b64 !== "string") throw new ProtocolError("bad_message", "chunk without data_b64");
    let bytes: Uint8Array;
    try {
      bytes = b64ToBytes(msg.data_b64);
    } catch {
      throw new ProtocolError("bad_message", "chunk data_b64 is not valid base64");
    }
    this.size += bytes.length;
    if (this.size > this.maxBytes) throw new ProtocolError("too_large", `reassembled payload exceeds ${this.maxBytes} bytes`);
    this.parts.push(bytes);
    return this.parts.length === this.total;
  }

  /** The complete response content, with the chunked item filled in. */
  content(): ContentItem[] {
    const all = new Uint8Array(this.size);
    let off = 0;
    for (const p of this.parts) {
      all.set(p, off);
      off += p.length;
    }
    const items = (this.head.content as Record<string, unknown>[]).map((item) => {
      if (item.chunked !== true) return item;
      const { chunked: _c, ...rest } = item;
      if (rest.type === "image" || rest.type === "audio" || rest.type === "file" || rest.type === "data") return { ...rest, data: bytesToB64(all) };
      const text = new TextDecoder().decode(all);
      if (rest.type === "text") return { ...rest, text };
      if (rest.type === "json") {
        try {
          return { ...rest, data: JSON.parse(text) };
        } catch {
          throw new ProtocolError("bad_message", "chunked json item is not valid JSON");
        }
      }
      throw new ProtocolError("bad_message", `cannot chunk content type ${String(rest.type)}`);
    });
    return normalizeContent(items);
  }
}

// ---------------------------------------------------------------------------------------------
// MCP conversion

export type McpContent = { type: "text"; text: string } | { type: "image"; data: string; mimeType: string } | { type: "audio"; data: string; mimeType: string };

export function toMcpContent(items: ContentItem[]): McpContent[] {
  const out: McpContent[] = [];
  for (const it of items) {
    if (it.type === "text") out.push({ type: "text", text: truncate(it.text) });
    else if (it.type === "json") out.push({ type: "text", text: truncate(JSON.stringify(it.data)) });
    else if (it.type === "image") {
      const bytes = Math.floor((it.data.length * 3) / 4);
      if (bytes > MAX_IMAGE_BYTES) out.push({ type: "text", text: `[image of ${bytes} bytes omitted: larger than ${MAX_IMAGE_BYTES}]` });
      else out.push({ type: "image", data: it.data, mimeType: it.mime_type });
    } else if (it.type === "audio") {
      const bytes = Math.floor((it.data.length * 3) / 4);
      if (bytes > MAX_AUDIO_BYTES) out.push({ type: "text", text: `[audio of ${bytes} bytes omitted: larger than ${MAX_AUDIO_BYTES}]` });
      else out.push({ type: "audio", data: it.data, mimeType: it.mime_type });
    } else if (it.type === "file") {
      out.push({ type: "text", text: fileText(it) });
    } else if (it.type === "data") {
      out.push({ type: "text", text: `[${Math.floor((it.data.length * 3) / 4)} bytes of a file omitted: a person can download it in the dashboard]` });
    }
  }
  return out;
}

function truncate(t: string): string {
  if (t.length <= MAX_TEXT_CHARS) return t;
  return t.slice(0, MAX_TEXT_CHARS) + `\n[truncated: ${t.length - MAX_TEXT_CHARS} more characters]`;
}

export function summarizeArgs(args: unknown, max = 500): string {
  let s: string;
  try {
    s = JSON.stringify(args ?? {});
  } catch {
    s = String(args);
  }
  return s.length > max ? s.slice(0, max) + "…" : s;
}
