-- Phones register themselves with a permanent id and their hardware details; the admin gives them names.
CREATE TABLE IF NOT EXISTS registered_devices (
  id           TEXT PRIMARY KEY,  -- random id the phone app creates once
  name         TEXT,              -- custom name set in the admin page, e.g. "Kalai's Pixel"
  model        TEXT,
  manufacturer TEXT,
  sdk          INTEGER,
  abis         TEXT NOT NULL DEFAULT '[]',
  platform     TEXT,              -- phone / tv / wear / auto
  details      TEXT NOT NULL DEFAULT '{}', -- everything else the phone reported (JSON)
  app_version  TEXT,
  first_seen   INTEGER,
  last_seen    INTEGER
);
