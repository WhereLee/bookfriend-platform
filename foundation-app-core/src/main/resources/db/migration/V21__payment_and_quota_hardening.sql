ALTER TABLE ord_orders ADD COLUMN request_hash CHAR(64) NULL AFTER idempotency_key;

ALTER TABLE pay_payments ADD COLUMN request_hash CHAR(64) NULL AFTER idempotency_key;

ALTER TABLE pay_payments
    ADD COLUMN active_order_id BIGINT GENERATED ALWAYS AS (
        CASE WHEN status IN ('INITIATED','PAYING') THEN order_id ELSE NULL END
    ) STORED,
    ADD UNIQUE KEY uk_pay_payments_active_order (active_order_id);

ALTER TABLE pay_refunds ADD COLUMN request_hash CHAR(64) NULL AFTER idempotency_key;

ALTER TABLE qt_reservations ADD COLUMN request_hash CHAR(64) NULL AFTER idempotency_key;

ALTER TABLE qt_usages
    ADD COLUMN actual_credits BIGINT NOT NULL DEFAULT 0 AFTER job_type,
    ADD COLUMN unbilled_credits BIGINT NOT NULL DEFAULT 0 AFTER actual_credits,
    ADD COLUMN request_hash CHAR(64) NULL AFTER idempotency_key;

UPDATE qt_usages u
JOIN qt_reservations r ON r.reservation_no = u.reservation_no
SET u.actual_credits = r.actual_credits,
    u.unbilled_credits = r.unbilled_credits
WHERE r.status = 'SETTLED';
