-- benchlink schema v2: benches (customizable pages of panels from several devices)

CREATE TABLE benches (
  id          TEXT PRIMARY KEY,               -- random id, in the URL
  name        TEXT NOT NULL,
  layout      TEXT NOT NULL DEFAULT '{"tiles":[]}',  -- JSON, checked by validateLayout (src/benches.ts)
  created_at  TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  created_by  TEXT NOT NULL DEFAULT '',
  updated_at  TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
  updated_by  TEXT NOT NULL DEFAULT ''
);
