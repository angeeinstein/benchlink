// Pairing (docs/DEVICE_MODEL.md section 1): the pure parts, tested on their own.
//
// A pairing link is https://<benchlink>/device/connect/pair#<secret>. The dashboard makes it, a
// device sends the secret and its name to POST /device/connect/pair and gets its id and key.

import { DEVICE_ID_RE } from "./protocol";

/** How long a pairing link works. */
export const PAIR_TTL_S = 600;
/** At most this many unused, unexpired links at once. */
export const PAIR_MAX_OPEN = 5;
/** The link's secret: 16 random bytes, base64url (22 characters). */
export const PAIR_TOKEN_RE = /^[A-Za-z0-9_-]{22}$/;
/** The code for typing: 8 digits. It can be guessed, so all open codes end after PAIR_CODE_TRIES tries. */
export const PAIR_CODE_RE = /^\d{8}$/;
export const PAIR_CODE_TRIES = 10;
/** The path of the pairing page and of the device's request. */
export const PAIR_PATH = "/device/connect/pair";

export function pairLink(origin: string, token: string): string {
  return origin.replace(/\/+$/, "") + PAIR_PATH + "#" + token;
}

/** 8 random digits, every code as likely as any other. */
export function newPairCode(random: () => number = () => crypto.getRandomValues(new Uint32Array(1))[0]): string {
  let n: number;
  do n = random();
  while (n >= 4_200_000_000); // above it, low codes would come up more often
  return String(n % 100_000_000).padStart(8, "0");
}

/** A device id from the name a device suggests ("Galaxy S24 Ultra" → "galaxy-s24-ultra"). */
export function deviceIdFromName(name: string): string {
  const id = name
    .normalize("NFKD")
    .replace(/[\u0300-\u036f]/g, "")
    .toLowerCase()
    .replace(/[^a-z0-9_-]+/g, "-")
    .replace(/-{2,}/g, "-")
    .replace(/^[-_]+|[-_]+$/g, "")
    .slice(0, 60)
    .replace(/[-_]+$/, "");
  return DEVICE_ID_RE.test(id) ? id : "device";
}

/** `base`, or `base-2`, `base-3`, … whichever is not taken yet. */
export function freeDeviceId(base: string, taken: Set<string>): string {
  if (!taken.has(base)) return base;
  for (let n = 2; ; n++) {
    const id = `${base}-${n}`;
    if (!taken.has(id)) return id;
  }
}

/** "pairing": a device has claimed the link and benchlink is creating it (not final). */
export type PairingState = "waiting" | "pairing" | "paired" | "expired" | "cancelled";

/** What the dashboard sees of a pairing: `now` and the times are ISO strings in UTC. */
export function pairingState(row: { expires_at: string; used_at: string | null; cancelled_at: string | null; device_id: string | null }, now: string): PairingState {
  if (row.device_id) return "paired";
  if (row.cancelled_at) return "cancelled";
  if (row.used_at) return "pairing";
  return row.expires_at > now ? "waiting" : "expired";
}

export interface PairRequest {
  /** The link's secret, or the code (8 digits). */
  token: string;
  name: string;
  label: string;
}

/** Checks a device's pairing request; an error text for the device, or the request. */
export function parsePairRequest(body: unknown): PairRequest | { error: string } {
  if (!body || typeof body !== "object") return { error: "send JSON: {\"token\": \"…\", \"name\": \"…\"}" };
  const b = body as Record<string, unknown>;
  let token = typeof b.token === "string" ? b.token.trim() : "";
  const digits = token.replace(/[ -]/g, "");
  if (PAIR_CODE_RE.test(digits)) token = digits; // typed as it is shown: "1234 5678"
  else if (!PAIR_TOKEN_RE.test(token)) return { error: "token: the part of the pairing link after '#', or the code of 8 digits" };
  const name = typeof b.name === "string" ? b.name.trim().slice(0, 100) : "";
  const label = typeof b.label === "string" ? b.label.trim().slice(0, 100) : "";
  return { token, name, label };
}

// -- instruments behind a gateway (docs/DEVICE_MODEL.md section 2, docs/PROTOCOL.md section 2.2) --

export const INSTRUMENT_PATH = "/device/connect/instrument";
/** At most this many instruments per gateway. */
export const MAX_INSTRUMENTS = 16;

export interface InstrumentRequest {
  name: string;
  label: string;
}

/** Checks a gateway's request for a new instrument; an error text for the device, or the request. */
export function parseInstrumentRequest(body: unknown): InstrumentRequest | { error: string } {
  if (!body || typeof body !== "object") return { error: "send JSON: {\"name\": \"…\", \"label\": \"…\"}" };
  const b = body as Record<string, unknown>;
  const name = typeof b.name === "string" ? b.name.trim().slice(0, 100) : "";
  const label = typeof b.label === "string" ? b.label.trim().slice(0, 100) : "";
  if (!name && !label) return { error: "name: what the instrument is called (e.g. rd6024)" };
  return { name, label };
}

/** The device key from `Authorization: Bearer <key>`, or null. */
export function bearerKey(header: string | null | undefined): string | null {
  const m = /^Bearer\s+(\S{16,200})$/.exec((header ?? "").trim());
  return m ? m[1] : null;
}
