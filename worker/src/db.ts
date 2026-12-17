// D1 access: device registry, keys and audit log.

export interface DeviceRow {
  id: string;
  label: string;
  read_only: number;
  kind: string;
  model: string;
  created_at: string;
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
  const r = await db.prepare("SELECT id, label, read_only, kind, model, created_at FROM devices ORDER BY id").all<DeviceRow>();
  return r.results;
}

export async function getDevice(db: D1Database, id: string): Promise<DeviceRow | null> {
  return db.prepare("SELECT id, label, read_only, kind, model, created_at FROM devices WHERE id = ?").bind(id).first<DeviceRow>();
}

export async function createDevice(db: D1Database, id: string, label: string, by: string): Promise<void> {
  await db.prepare("INSERT INTO devices (id, label, created_by) VALUES (?, ?, ?)").bind(id, label, by).run();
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
