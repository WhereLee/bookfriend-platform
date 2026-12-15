-- Read-only audit for pay_callbacks after V23 deduplication.
SELECT COUNT(*) AS total_callbacks,
       SUM(CASE WHEN applied = FALSE THEN 1 ELSE 0 END) AS unapplied_callbacks,
       SUM(CASE WHEN amount_cents IS NULL OR callback_status IS NULL THEN 1 ELSE 0 END) AS incomplete_legacy_rows
FROM pay_callbacks;

-- Any row that was kept with legacy NULL fields but whose payment/refund evidence shows a callback was processed.
SELECT c.payment_no, c.external_txn_id, c.applied, c.amount_cents, c.callback_status,
       p.status AS payment_status, p.external_txn_id AS payment_external_txn_id,
       p.refunded_cents, p.amount_cents AS payment_amount_cents
FROM pay_callbacks c
JOIN pay_payments p ON p.payment_no = c.payment_no
WHERE c.amount_cents IS NULL
   OR c.callback_status IS NULL
   OR (c.applied = FALSE AND p.status = 'SUCCEEDED')
ORDER BY c.id;

-- Duplicate callback keys that would make the V23/V25 unique keys unsafe (must be empty).
SELECT payment_no, external_txn_id, COUNT(*) AS copies
FROM pay_callbacks
GROUP BY payment_no, external_txn_id
HAVING COUNT(*) > 1;

SELECT external_txn_id, COUNT(*) AS copies
FROM pay_callbacks
GROUP BY external_txn_id
HAVING COUNT(*) > 1;
