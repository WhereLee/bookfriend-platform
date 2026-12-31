-- Renewal retries are spaced from the previous failed attempt instead of the period end, so a
-- restarted instance no longer burns the remaining retry schedule back-to-back after downtime.
ALTER TABLE subscriptions
    ADD COLUMN renewal_last_attempt_at DATETIME(3) NULL AFTER renewal_failures;
