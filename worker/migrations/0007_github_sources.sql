-- Apps that follow a GitHub repository's releases.
CREATE TABLE IF NOT EXISTS sources (
  package      TEXT PRIMARY KEY,
  repo         TEXT NOT NULL,                  -- "owner/name"
  pattern      TEXT NOT NULL DEFAULT '*.apk',  -- which release files to take (* and ?)
  auto_publish INTEGER NOT NULL DEFAULT 1,     -- 0 = new versions arrive as drafts
  prerelease   INTEGER NOT NULL DEFAULT 0,     -- 1 = pre-releases count too
  last_release TEXT,                           -- the release already handled (its id and file ids)
  last_checked INTEGER,
  last_status  TEXT,                           -- what the last check did, shown in the admin page
  last_ok      INTEGER NOT NULL DEFAULT 1
);
