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
export const ESTOP_TIMEOUT_MS = 10_000;

// Limits for what is handed to the model.
export const MAX_TEXT_CHARS = 200_000;
export const MAX_IMAGE_BYTES = 5 * 1024 * 1024;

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
  | { type: "image"; mime_type: string; data: string };

export interface ActionSpec {
  name: string;
  description: string;
  input_schema: JsonSchema;
  mutating: boolean;
}

export interface Manifest {
  vendor: string;
  model: string;
  kind: string;
  description: string;
  supports_scpi: boolean;
  actions: ActionSpec[];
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
    const name = str(act.name, 64);
    if (!ACTION_NAME_RE.test(name)) throw new ProtocolError("bad_message", `invalid action name ${JSON.stringify(act.name)}`);
    if (seen.has(name)) throw new ProtocolError("bad_message", `duplicate action ${name}`);
    seen.add(name);
    if (name === "scpi") continue; // reserved, provided by the hub when supports_scpi
    const schema = act.input_schema && typeof act.input_schema === "object" ? (act.input_schema as JsonSchema) : { type: "object" };
    actions.push({ name, description: str(act.description, 2000), input_schema: schema, mutating: act.mutating === true });
  }
  if (!seen.has("emergency_stop")) throw new ProtocolError("bad_message", "manifest must include the action 'emergency_stop'");
  return {
    vendor: str(m.vendor, 100),
    model: str(m.model, 100),
    kind: str(m.kind, 50) || "generic",
    description: str(m.description, 2000),
    supports_scpi: m.supports_scpi === true,
    actions,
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

/** True if every part of the command is a query (header ends with '?'). See PROTOCOL.md section 4. */
export function isQuery(command: string): boolean {
  const c = command.replace(/\n$/, "");
  if (!c.trim()) return false;
  // eslint-disable-next-line no-control-regex
  if (/[\x00-\x08\x0a-\x1f\x7f]/.test(c)) return false;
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
      if (rest.type === "image") return { ...rest, data: bytesToB64(all) };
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

export type McpContent = { type: "text"; text: string } | { type: "image"; data: string; mimeType: string };

export function toMcpContent(items: ContentItem[]): McpContent[] {
  const out: McpContent[] = [];
  for (const it of items) {
    if (it.type === "text") out.push({ type: "text", text: truncate(it.text) });
    else if (it.type === "json") out.push({ type: "text", text: truncate(JSON.stringify(it.data)) });
    else if (it.type === "image") {
      const bytes = Math.floor((it.data.length * 3) / 4);
      if (bytes > MAX_IMAGE_BYTES) out.push({ type: "text", text: `[image of ${bytes} bytes omitted: larger than ${MAX_IMAGE_BYTES}]` });
      else out.push({ type: "image", data: it.data, mimeType: it.mime_type });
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
