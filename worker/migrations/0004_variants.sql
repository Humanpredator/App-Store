-- Variants: apps with different packages shown as one app on phones (e.g. "Non-clone" and "Clone").
ALTER TABLE apps ADD COLUMN group_key TEXT; -- package of the app this one is a variant of; null = its own group
ALTER TABLE apps ADD COLUMN variant TEXT;   -- variant name shown on phones, e.g. "Clone"
