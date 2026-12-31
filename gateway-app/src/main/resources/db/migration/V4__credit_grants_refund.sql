-- M3: refund audit columns on credit_grants (mark refunded grants; remaining_micros set to 0 on refund).
ALTER TABLE credit_grants
    ADD COLUMN refunded_at DATETIME(3) NULL AFTER expires_at,
    ADD COLUMN refund_no VARCHAR(40) NULL AFTER refunded_at;
