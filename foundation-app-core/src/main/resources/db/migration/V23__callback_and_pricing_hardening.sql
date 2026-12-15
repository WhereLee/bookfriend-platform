ALTER TABLE pay_callbacks
    ADD COLUMN amount_cents BIGINT NULL AFTER signature,
    ADD COLUMN callback_status VARCHAR(16) NULL AFTER amount_cents,
    ADD COLUMN reason VARCHAR(500) NULL AFTER callback_status,
    ADD COLUMN updated_at DATETIME(3) NULL AFTER received_at;

DELETE broken FROM pay_callbacks broken
JOIN pay_callbacks keep
  ON broken.payment_no = keep.payment_no
 AND broken.external_txn_id = keep.external_txn_id
 AND broken.id > keep.id;

ALTER TABLE pay_callbacks
    DROP INDEX uk_pay_callbacks_replay,
    ADD UNIQUE KEY uk_pay_callbacks_txn (payment_no, external_txn_id),
    ADD KEY idx_pay_callbacks_unapplied (applied, received_at);

ALTER TABLE qt_reservations
    ADD COLUMN pricing_rule_id BIGINT NULL AFTER request_hash;

ALTER TABLE qt_usages
    ADD COLUMN pricing_rule_id BIGINT NULL AFTER request_hash,
    ADD COLUMN input_credits_per_k BIGINT NULL AFTER pricing_rule_id,
    ADD COLUMN output_credits_per_k BIGINT NULL AFTER input_credits_per_k,
    ADD COLUMN reasoning_credits_per_k BIGINT NULL AFTER output_credits_per_k,
    ADD COLUMN cached_credits_per_k BIGINT NULL AFTER reasoning_credits_per_k;
