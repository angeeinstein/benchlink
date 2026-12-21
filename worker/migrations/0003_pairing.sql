-- Pairing links (docs/DEVICE_MODEL.md section 1): made in the dashboard, used once by a device
-- (POST /device/connect/pair) to get its device id and key.

CREATE TABLE pairings (
  id          TEXT PRIMARY KEY,               -- public id: the dashboard watches the pairing with it
  token_hash  TEXT NOT NULL UNIQUE,           -- hex SHA-256 of the link's secret; the secret is never stored
  created_at  TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  created_by  TEXT NOT NULL DEFAULT '',       -- GitHub login (or Access email) of who made it
  expires_at  TEXT NOT NULL,
  used_at     TEXT,                           -- set once: a device claimed it (or it was cancelled)
  cancelled_at TEXT,                          -- cancelled in the dashboard, or the device could not be created
  device_id   TEXT                            -- the device that paired with it
);
CREATE INDEX idx_pairings_expires ON pairings(expires_at);
