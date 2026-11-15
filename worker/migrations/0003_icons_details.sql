-- App logos (stored in R2), more per-version details from the APK, and per-device visibility.
ALTER TABLE apps ADD COLUMN icon_key TEXT;                       -- R2 key of the logo, null = none
ALTER TABLE apps ADD COLUMN icon_type TEXT;                      -- image/png, image/webp, image/jpeg
ALTER TABLE apps ADD COLUMN icon_bg INTEGER;                     -- ARGB background for adaptive-icon foregrounds
ALTER TABLE apps ADD COLUMN icon_custom INTEGER NOT NULL DEFAULT 0; -- 1 = uploaded by hand, keep it on new uploads
ALTER TABLE apps ADD COLUMN devices TEXT NOT NULL DEFAULT '[]'; -- JSON array of device models allowed to see the app; [] = all
ALTER TABLE versions ADD COLUMN target_sdk INTEGER;
ALTER TABLE versions ADD COLUMN permissions TEXT NOT NULL DEFAULT '[]';

-- Phones that have opened the store (so the admin page can offer them as targets).
CREATE TABLE IF NOT EXISTS devices (
  model        TEXT PRIMARY KEY,   -- e.g. "Pixel 9a"
  manufacturer TEXT,
  sdk          INTEGER,
  abis         TEXT,
  last_seen    INTEGER
);
