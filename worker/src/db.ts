// D1 access: device registry, keys and audit log.

import { newPairCode, PAIR_CODE_TRIES } from "./pairing";

export interface DeviceRow {
  id: string;
  label: string;
  read_only: number;
  kind: string;
  model: string;
  created_at: string;
  /** The device it is reached through (a phone or PC agent that added it), null for a device of its own. */
  gateway_id: string | null;
}

export interface KeyRow {
  id: string;
  device_id: string;
  key_prefix: string;
  created_at: string;
  created_by: string;
  revoked_at: string | null;
  last_used_at: string | null;
}

export interface AuditRow {
  id: number;
  ts: string;
  caller: string;
  device_id: string;
  tool: string;
  action: string;
  args: string;
  ok: number;
  error: string | null;
  duration_ms: number;
}

export interface AuditEntry {
  caller: string;
  device_id: string;
  tool: string;
  action: string;
  args: string;
  ok: boolean;
  error?: string | null;
  duration_ms: number;
}

// -- crypto helpers ----------------------------------------------------------------------------

export function randomToken(bytes = 32): string {
  const b = new Uint8Array(bytes);
  crypto.getRandomValues(b);
  return base64url(b);
}

export function base64url(b: Uint8Array): string {
  let s = "";
  for (const x of b) s += String.fromCharCode(x);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export async function sha256Hex(text: string): Promise<string> {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(d)].map((x) => x.toString(16).padStart(2, "0")).join("");
}

// -- devices -----------------------------------------------------------------------------------

export async function listDevices(db: D1Database): Promise<DeviceRow[]> {
  const r = await db.prepare("SELECT id, label, read_only, kind, model, created_at, gateway_id FROM devices ORDER BY id").all<DeviceRow>();
  return r.results;
}

export async function getDevice(db: D1Database, id: string): Promise<DeviceRow | null> {
  return db.prepare("SELECT id, label, read_only, kind, model, created_at, gateway_id FROM devices WHERE id = ?").bind(id).first<DeviceRow>();
}

export async function createDevice(db: D1Database, id: string, label: string, by: string, gatewayId: string | null = null): Promise<void> {
  await db.prepare("INSERT INTO devices (id, label, created_by, gateway_id) VALUES (?, ?, ?, ?)").bind(id, label, by, gatewayId).run();
}

/** The phone or PC [id] is reached through from now on. */
export async function setGateway(db: D1Database, id: string, gatewayId: string | null): Promise<void> {
  await db.prepare("UPDATE devices SET gateway_id = ? WHERE id = ?").bind(gatewayId, id).run();
}

/** The instruments a gateway added (docs/DEVICE_MODEL.md section 2). */
export async function listInstruments(db: D1Database, gatewayId: string): Promise<string[]> {
  const r = await db.prepare("SELECT id FROM devices WHERE gateway_id = ? ORDER BY id").bind(gatewayId).all<{ id: string }>();
  return r.results.map((x) => x.id);
}

export async function deleteDevice(db: D1Database, id: string): Promise<void> {
  await db.batch([
    db.prepare("DELETE FROM device_keys WHERE device_id = ?").bind(id),
    db.prepare("DELETE FROM devices WHERE id = ?").bind(id),
  ]);
}

export async function setReadOnly(db: D1Database, id: string, readOnly: boolean): Promise<void> {
  await db.prepare("UPDATE devices SET read_only = ? WHERE id = ?").bind(readOnly ? 1 : 0, id).run();
}

export async function setLabel(db: D1Database, id: string, label: string): Promise<void> {
  await db.prepare("UPDATE devices SET label = ? WHERE id = ?").bind(label, id).run();
}

export async function updateDeviceInfo(db: D1Database, id: string, kind: string, model: string): Promise<void> {
  await db.prepare("UPDATE devices SET kind = ?, model = ? WHERE id = ? AND (kind != ? OR model != ?)").bind(kind, model, id, kind, model).run();
}

// -- keys --------------------------------------------------------------------------------------

/** Create a new key for a device. Returns the key in clear text: show it once, never store it. */
export async function createKey(db: D1Database, deviceId: string, by: string): Promise<{ id: string; key: string }> {
  const key = randomToken(32); // 43 characters base64url
  const id = "k_" + randomToken(6);
  await db
    .prepare("INSERT INTO device_keys (id, device_id, key_hash, key_prefix, created_by) VALUES (?, ?, ?, ?, ?)")
    .bind(id, deviceId, await sha256Hex(key), key.slice(0, 6), by)
    .run();
  return { id, key };
}

export async function lookupKey(db: D1Database, key: string): Promise<{ id: string; device_id: string } | null> {
  if (!key || key.length > 200) return null;
  return db
    .prepare("SELECT id, device_id FROM device_keys WHERE key_hash = ? AND revoked_at IS NULL")
    .bind(await sha256Hex(key))
    .first<{ id: string; device_id: string }>();
}

export async function isKeyActive(db: D1Database, keyId: string): Promise<boolean> {
  const r = await db.prepare("SELECT 1 AS x FROM device_keys WHERE id = ? AND revoked_at IS NULL").bind(keyId).first();
  return !!r;
}

export async function touchKey(db: D1Database, keyId: string): Promise<void> {
  await db.prepare("UPDATE device_keys SET last_used_at = strftime('%Y-%m-%dT%H:%M:%fZ', 'now') WHERE id = ?").bind(keyId).run();
}

export async function listKeys(db: D1Database): Promise<KeyRow[]> {
  const r = await db
    .prepare("SELECT id, device_id, key_prefix, created_at, created_by, revoked_at, last_used_at FROM device_keys ORDER BY created_at DESC")
    .all<KeyRow>();
  return r.results;
}

export async function revokeKey(db: D1Database, keyId: string): Promise<{ device_id: string } | null> {
  const row = await db.prepare("SELECT device_id FROM device_keys WHERE id = ? AND revoked_at IS NULL").bind(keyId).first<{ device_id: string }>();
  if (!row) return null;
  await db.prepare("UPDATE device_keys SET revoked_at = strftime('%Y-%m-%dT%H:%M:%fZ', 'now') WHERE id = ?").bind(keyId).run();
  return row;
}

// -- audit -------------------------------------------------------------------------------------

export async function writeAudit(db: D1Database, e: AuditEntry): Promise<void> {
  await db
    .prepare("INSERT INTO audit_log (caller, device_id, tool, action, args, ok, error, duration_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
    .bind(e.caller, e.device_id, e.tool, e.action, e.args.slice(0, 1000), e.ok ? 1 : 0, e.error ? e.error.slice(0, 1000) : null, Math.round(e.duration_ms))
    .run();
}

export async function readAudit(db: D1Database, deviceId: string | undefined, limit: number): Promise<AuditRow[]> {
  const n = Math.max(1, Math.min(500, Math.floor(limit) || 50));
  const stmt = deviceId
    ? db.prepare("SELECT * FROM audit_log WHERE device_id = ? ORDER BY id DESC LIMIT ?").bind(deviceId, n)
    : db.prepare("SELECT * FROM audit_log ORDER BY id DESC LIMIT ?").bind(n);
  return (await stmt.all<AuditRow>()).results;
}

export interface AuditQuery {
  deviceId?: string;
  /** Substring of the caller (case-insensitive). */
  caller?: string;
  errorsOnly?: boolean;
  source?: "claude" | "dashboard";
  limit: number;
}

export async function queryAudit(db: D1Database, q: AuditQuery): Promise<AuditRow[]> {
  const where: string[] = [];
  const binds: (string | number)[] = [];
  if (q.deviceId) {
    where.push("device_id = ?");
    binds.push(q.deviceId);
  }
  if (q.caller) {
    where.push("instr(lower(caller), lower(?)) > 0");
    binds.push(q.caller);
  }
  if (q.errorsOnly) where.push("ok = 0");
  // who: requests from the dashboard (caller "dashboard:<login>") or from Claude (everything else)
  if (q.source === "dashboard") where.push("caller LIKE 'dashboard:%'");
  else if (q.source === "claude") where.push("caller NOT LIKE 'dashboard:%'");
  binds.push(Math.max(1, Math.min(500, Math.floor(q.limit) || 50)));
  const sql = `SELECT * FROM audit_log${where.length ? ` WHERE ${where.join(" AND ")}` : ""} ORDER BY id DESC LIMIT ?`;
  return (await db.prepare(sql).bind(...binds).all<AuditRow>()).results;
}

export async function listDeviceKeys(db: D1Database, deviceId: string): Promise<KeyRow[]> {
  const r = await db
    .prepare("SELECT id, device_id, key_prefix, created_at, created_by, revoked_at, last_used_at FROM device_keys WHERE device_id = ? ORDER BY created_at DESC")
    .bind(deviceId)
    .all<KeyRow>();
  return r.results;
}

// -- pairing links (src/pairing.ts, docs/DEVICE_MODEL.md section 1) ----------------------------

export interface PairingRow {
  id: string;
  created_at: string;
  created_by: string;
  expires_at: string;
  used_at: string | null;
  cancelled_at: string | null;
  device_id: string | null;
  code_tries: number;
}

const NOW = "strftime('%Y-%m-%dT%H:%M:%fZ', 'now')";

/** Unused links that still work. */
export async function countOpenPairings(db: D1Database): Promise<number> {
  const r = await db.prepare(`SELECT COUNT(*) AS n FROM pairings WHERE used_at IS NULL AND expires_at > ${NOW}`).first<{ n: number }>();
  return r?.n ?? 0;
}

/** Forgets links that ended more than a day ago. */
export async function purgePairings(db: D1Database): Promise<void> {
  await db.prepare("DELETE FROM pairings WHERE expires_at < strftime('%Y-%m-%dT%H:%M:%fZ', 'now', '-1 day')").run();
}

/** A new pairing link's secret and code (clear text: only in this answer) and its public id. */
export async function createPairing(db: D1Database, by: string, ttlS: number): Promise<{ id: string; token: string; code: string; expires_at: string }> {
  const code = newPairCode();
  const token = randomToken(16);
  const id = "p_" + randomToken(9);
  const row = await db
    .prepare(`INSERT INTO pairings (id, token_hash, code_hash, created_by, expires_at) VALUES (?, ?, ?, ?, strftime('%Y-%m-%dT%H:%M:%fZ', 'now', ?)) RETURNING expires_at`)
    .bind(id, await sha256Hex(token), await sha256Hex(code), by, `+${Math.round(ttlS)} seconds`)
    .first<{ expires_at: string }>();
  return { id, token, code, expires_at: row?.expires_at ?? "" };
}

export async function getPairing(db: D1Database, id: string): Promise<(PairingRow & { now: string }) | null> {
  return db
    .prepare(`SELECT id, created_at, created_by, expires_at, used_at, cancelled_at, device_id, code_tries, ${NOW} AS now FROM pairings WHERE id = ?`)
    .bind(id)
    .first<PairingRow & { now: string }>();
}

/** Ends a link that is still waiting; false if it was used, cancelled or unknown. */
export async function cancelPairing(db: D1Database, id: string): Promise<boolean> {
  const r = await db.prepare(`UPDATE pairings SET used_at = ${NOW}, cancelled_at = ${NOW} WHERE id = ? AND used_at IS NULL`).bind(id).run();
  return (r.meta.changes ?? 0) > 0;
}

/** Uses a link once: only one request can claim it, and only while it works. */
export async function claimPairing(db: D1Database, token: string): Promise<{ id: string; created_by: string } | null> {
  return db
    .prepare(`UPDATE pairings SET used_at = ${NOW} WHERE token_hash = ? AND used_at IS NULL AND expires_at > ${NOW} RETURNING id, created_by`)
    .bind(await sha256Hex(token))
    .first<{ id: string; created_by: string }>();
}

/**
 * The same with the code of 8 digits. Every try counts for all open codes, right or wrong, in one
 * transaction with the claim, so many requests at once do not get more tries.
 */
export async function claimPairingByCode(db: D1Database, code: string): Promise<{ id: string; created_by: string } | null> {
  const open = `used_at IS NULL AND code_hash IS NOT NULL AND expires_at > ${NOW}`;
  const [claimed] = await db.batch<{ id: string; created_by: string }>([
    db
      .prepare(`UPDATE pairings SET used_at = ${NOW} WHERE id = (SELECT id FROM pairings WHERE code_hash = ? AND code_tries < ? AND ${open} LIMIT 1) RETURNING id, created_by`)
      .bind(await sha256Hex(code), PAIR_CODE_TRIES),
    db.prepare(`UPDATE pairings SET code_tries = code_tries + 1 WHERE ${open}`),
  ]);
  return claimed.results[0] ?? null;
}

/** A claimed link whose device could not be created: ended, so the dashboard stops waiting. */
export async function failPairing(db: D1Database, id: string): Promise<void> {
  await db.prepare(`UPDATE pairings SET cancelled_at = ${NOW} WHERE id = ?`).bind(id).run();
}

export async function setPairingDevice(db: D1Database, id: string, deviceId: string): Promise<void> {
  await db.prepare("UPDATE pairings SET device_id = ? WHERE id = ?").bind(deviceId, id).run();
}
