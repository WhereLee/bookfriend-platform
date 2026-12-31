-- M4: stable dedupe key so reruns stay idempotent even after the human note is appended on resolution.
ALTER TABLE reconciliation_items
    ADD COLUMN dedupe_key CHAR(64) NULL AFTER note,
    ADD KEY idx_reconciliation_items_dedupe (run_id, dedupe_key);
