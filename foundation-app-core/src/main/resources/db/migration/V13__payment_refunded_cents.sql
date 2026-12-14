


ALTER TABLE pay_payments ADD COLUMN refunded_cents BIGINT NOT NULL DEFAULT 0 AFTER amount_cents;

UPDATE pay_payments
SET refunded_cents = COALESCE((
    SELECT SUM(r.amount_cents) FROM pay_refunds r
    WHERE r.payment_id = pay_payments.id AND r.status = 'SUCCEEDED'
), 0);
