-- OPS-8: optimistic locking for operator-edited catalog rows (channels / plans / credit packs).
ALTER TABLE plans ADD COLUMN version INT NOT NULL DEFAULT 0 AFTER status;
ALTER TABLE credit_packs ADD COLUMN version INT NOT NULL DEFAULT 0 AFTER status;
ALTER TABLE upstream_channels ADD COLUMN version INT NOT NULL DEFAULT 0 AFTER status;
