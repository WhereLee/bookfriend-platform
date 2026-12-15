ALTER TABLE qt_reservations
    ADD COLUMN input_credits_per_k BIGINT NULL AFTER pricing_rule_id,
    ADD COLUMN output_credits_per_k BIGINT NULL AFTER input_credits_per_k,
    ADD COLUMN reasoning_credits_per_k BIGINT NULL AFTER output_credits_per_k,
    ADD COLUMN cached_credits_per_k BIGINT NULL AFTER reasoning_credits_per_k;

UPDATE qt_reservations r
JOIN qt_pricing_rules p ON p.id = r.pricing_rule_id
SET r.input_credits_per_k = p.input_credits_per_k,
    r.output_credits_per_k = p.output_credits_per_k,
    r.reasoning_credits_per_k = p.reasoning_credits_per_k,
    r.cached_credits_per_k = p.cached_credits_per_k
WHERE r.pricing_rule_id IS NOT NULL
  AND (r.input_credits_per_k IS NULL
       OR r.output_credits_per_k IS NULL
       OR r.reasoning_credits_per_k IS NULL
       OR r.cached_credits_per_k IS NULL);

UPDATE wlt_token_txns t
JOIN qt_reservations r
  ON t.ref_type = 'reservation'
 AND (t.idempotency_key = CONCAT('late:', r.reservation_no)
      OR t.idempotency_key = CONCAT('overage:', r.reservation_no))
SET t.user_id = r.user_id
WHERE t.user_id IS NULL;

ALTER TABLE pay_callbacks
    ADD UNIQUE KEY uk_pay_callbacks_external_txn (external_txn_id);
