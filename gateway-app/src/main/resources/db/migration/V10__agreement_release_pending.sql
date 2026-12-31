-- P2-3: decouple reader auto-renew cancellation from channel availability.
-- The reader's switch flips locally at once (auto_renew=0 + cancel_requested_at); channel agreement
-- termination is confirmed asynchronously (agreement_cancelled_at, agreement_no cleared) with the
-- renewal job retrying until the channel confirms. Existing rows keep NULLs (already consistent).
ALTER TABLE subscriptions
    ADD COLUMN cancel_requested_at DATETIME(3) NULL AFTER renewal_last_attempt_at,
    ADD COLUMN agreement_cancelled_at DATETIME(3) NULL AFTER cancel_requested_at,
    ADD COLUMN agreement_cancel_attempts INT NOT NULL DEFAULT 0 AFTER agreement_cancelled_at,
    ADD COLUMN agreement_cancel_last_attempt_at DATETIME(3) NULL AFTER agreement_cancel_attempts;
