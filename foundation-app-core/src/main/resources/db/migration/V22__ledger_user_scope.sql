ALTER TABLE wlt_pay_txns ADD COLUMN user_id BIGINT NULL AFTER ref_id;
ALTER TABLE wlt_token_txns ADD COLUMN user_id BIGINT NULL AFTER ref_id;

UPDATE wlt_pay_txns t
JOIN ord_orders o ON t.ref_type = 'order' AND o.id = t.ref_id
SET t.user_id = o.user_id
WHERE t.user_id IS NULL;

UPDATE wlt_token_txns t
JOIN ord_orders o ON t.ref_type = 'order' AND o.id = t.ref_id
SET t.user_id = o.user_id
WHERE t.user_id IS NULL;

UPDATE wlt_token_txns t
JOIN qt_reservations r ON t.ref_type = 'reservation'
    AND (t.idempotency_key = CONCAT('settle:', r.reservation_no)
         OR t.idempotency_key = CONCAT('release:', r.reservation_no))
SET t.user_id = r.user_id
WHERE t.user_id IS NULL;

UPDATE wlt_token_txns
SET user_id = CAST(SUBSTRING_INDEX(SUBSTRING_INDEX(idempotency_key, ':', 3), ':', -1) AS UNSIGNED)
WHERE user_id IS NULL
  AND ref_type = 'reservation'
  AND idempotency_key LIKE 'freeze:reserve:%';

ALTER TABLE wlt_pay_txns ADD KEY idx_wlt_pay_txns_user (user_id);
ALTER TABLE wlt_token_txns ADD KEY idx_wlt_token_txns_user (user_id);
