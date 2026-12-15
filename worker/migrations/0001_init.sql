-- benchlink schema v1

CREATE TABLE devices (
  id          TEXT PRIMARY KEY,               -- device_id, e.g. 'mho934'
  label       TEXT NOT NULL DEFAULT '',
  read_only   INTEGER NOT NULL DEFAULT 0,
  kind        TEXT NOT NULL DEFAULT '',       -- from the last manifest
  model       TEXT NOT NULL DEFAULT '',
  created_at  TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  created_by  TEXT NOT NULL DEFAULT ''
);

CREATE TABLE device_keys (
  id          TEXT PRIMARY KEY,               -- random id, shown in the dashboard
  device_id   TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  key_hash    TEXT NOT NULL UNIQUE,           -- hex SHA-256 of the key; the key itself is never stored
  key_prefix  TEXT NOT NULL,                  -- first characters, to recognise a key
  created_at  TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  created_by  TEXT NOT NULL DEFAULT '',
  revoked_at  TEXT,
  last_used_at TEXT
);
CREATE INDEX idx_device_keys_device ON device_keys(device_id);

CREATE TABLE audit_log (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  ts          TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  caller      TEXT NOT NULL,                  -- GitHub login, or 'dashboard:<login>'
  device_id   TEXT NOT NULL,
  tool        TEXT NOT NULL,                  -- MCP tool or dashboard action
  action      TEXT NOT NULL,                  -- device action
  args        TEXT NOT NULL DEFAULT '',       -- truncated JSON
  ok          INTEGER NOT NULL,
  error       TEXT,
  duration_ms INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX idx_audit_ts ON audit_log(ts);
CREATE INDEX idx_audit_device_ts ON audit_log(device_id, ts);
