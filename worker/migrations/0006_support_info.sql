-- Support details per app: notes and direct links (website, chat, mirror, email...), shown on phones.
ALTER TABLE apps ADD COLUMN info TEXT NOT NULL DEFAULT '{}'; -- JSON {notes, links: [{label, url}]}
