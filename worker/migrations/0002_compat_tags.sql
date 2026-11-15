-- Adds per-app tags, and per-version CPU types (ABIs), platforms, release notes and a published flag.
-- One version code may have several APKs (one per CPU type), so the unique key now includes abis.

ALTER TABLE apps ADD COLUMN tags TEXT NOT NULL DEFAULT '[]';

CREATE TABLE versions_new (
  id           INTEGER PRIMARY KEY AUTOINCREMENT,
  package      TEXT NOT NULL,
  version_code INTEGER NOT NULL,
  version_name TEXT,
  r2_key       TEXT NOT NULL,
  size         INTEGER,
  min_sdk      INTEGER,
  abis         TEXT NOT NULL DEFAULT '[]',        -- JSON array; [] = runs on every CPU
  platforms    TEXT NOT NULL DEFAULT '["phone"]', -- JSON array of phone / tv / wear / auto
  notes        TEXT NOT NULL DEFAULT '',          -- release notes
  published    INTEGER NOT NULL DEFAULT 1,        -- 0 = uploaded, waiting for review in the admin page
  source_url   TEXT,
  created_at   INTEGER,
  UNIQUE (package, version_code, abis)
);

INSERT INTO versions_new (id, package, version_code, version_name, r2_key, size, min_sdk, source_url, created_at)
  SELECT id, package, version_code, version_name, r2_key, size, min_sdk, source_url, created_at FROM versions;

DROP TABLE versions;
ALTER TABLE versions_new RENAME TO versions;
CREATE INDEX IF NOT EXISTS versions_package ON versions (package, version_code DESC);
