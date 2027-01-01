-- AUTH-4: service tokens expire (new tokens get a 90-day TTL; legacy rows stay NULL = no expiry).
ALTER TABLE service_tokens ADD COLUMN expires_at DATETIME(3) NULL AFTER revoked_at;

-- PAY-6: a reconciliation diff keyed by (run, dedupe_key) is unique; NULL keys (legacy) stay valid.
ALTER TABLE reconciliation_items ADD UNIQUE KEY uk_reconciliation_items_dedupe (run_id, dedupe_key);
