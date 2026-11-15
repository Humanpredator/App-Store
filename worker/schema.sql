-- Full schema for a fresh database (an existing one is upgraded by migrations/).
CREATE TABLE IF NOT EXISTS apps (
  package     TEXT PRIMARY KEY,
  name        TEXT NOT NULL,
  description TEXT NOT NULL DEFAULT '',
  support     TEXT NOT NULL DEFAULT '[]', -- JSON array of package names this app needs installed
  is_support  INTEGER NOT NULL DEFAULT 0, -- 1 = a support app (shown with a "Support" tag)
  tags        TEXT NOT NULL DEFAULT '[]', -- JSON array of free-form tags
  icon_key    TEXT,                       -- R2 key of the logo, null = none
  icon_type   TEXT,
  icon_bg     INTEGER,                    -- ARGB background for adaptive-icon foregrounds
  icon_custom INTEGER NOT NULL DEFAULT 0, -- 1 = uploaded by hand
  devices     TEXT NOT NULL DEFAULT '[]', -- JSON array of device models allowed to see the app; [] = all
  group_key   TEXT,                       -- package of the app this one is a variant of; null = its own group
  variant     TEXT,                       -- variant name, e.g. "Clone"
  updated_at  INTEGER
);

CREATE TABLE IF NOT EXISTS versions (
  id           INTEGER PRIMARY KEY AUTOINCREMENT,
  package      TEXT NOT NULL,
  version_code INTEGER NOT NULL,
  version_name TEXT,
  r2_key       TEXT NOT NULL,
  size         INTEGER,
  min_sdk      INTEGER,
  target_sdk   INTEGER,
  permissions  TEXT NOT NULL DEFAULT '[]',
  abis         TEXT NOT NULL DEFAULT '[]',        -- JSON array; [] = runs on every CPU
  platforms    TEXT NOT NULL DEFAULT '["phone"]', -- JSON array of phone / tv / wear / auto
  notes        TEXT NOT NULL DEFAULT '',          -- release notes
  published    INTEGER NOT NULL DEFAULT 1,        -- 0 = waiting for review in the admin page
  source_url   TEXT,
  created_at   INTEGER,
  UNIQUE (package, version_code, abis)
);

CREATE INDEX IF NOT EXISTS versions_package ON versions (package, version_code DESC);

CREATE TABLE IF NOT EXISTS devices (
  model        TEXT PRIMARY KEY,
  manufacturer TEXT,
  sdk          INTEGER,
  abis         TEXT,
  last_seen    INTEGER
);
