-- Read-only audit for MockPay channel reconciliation (expects V27/V28 applied).
-- Run with: mysql -uroot -p"$MYSQL_ROOT_PASSWORD" foundation < scripts/audit-mockpay-recon.sql

-- Recent reconciliation reports.
SELECT id, run_at, scope, status, created_at
FROM mockpay_recon_reports
ORDER BY id DESC
LIMIT 10;

-- Latest report payload (checks and mismatch detail for manual follow-up).
SELECT id, run_at, scope, status, diff_json
FROM mockpay_recon_reports
ORDER BY id DESC
LIMIT 1;

-- Payment channel linkage summary.
SELECT status, COUNT(*) AS payments,
       SUM(CASE WHEN channel_payment_no IS NOT NULL THEN 1 ELSE 0 END) AS channel_linked,
       SUM(CASE WHEN channel_payment_no IS NULL THEN 1 ELSE 0 END) AS channel_unlinked
FROM pay_payments
GROUP BY status
ORDER BY status;

-- Refund channel linkage summary.
SELECT status, COUNT(*) AS refunds,
       SUM(CASE WHEN channel_refund_no IS NOT NULL THEN 1 ELSE 0 END) AS channel_linked,
       SUM(CASE WHEN channel_refund_no IS NULL THEN 1 ELSE 0 END) AS channel_unlinked
FROM pay_refunds
GROUP BY status
ORDER BY status;

-- Callback inbox status; verified = FALSE rows are legacy read-only rows.
SELECT status, verified, COUNT(*) AS callbacks
FROM pay_callbacks
GROUP BY status, verified
ORDER BY verified, status;

-- Verified callbacks that reached DEAD and require manual replay.
SELECT id, payment_no, external_txn_id, status, attempt_count, last_error, received_at
FROM pay_callbacks
WHERE verified = TRUE AND status = 'DEAD'
ORDER BY id;

-- Refunds that are still in flight, UNKNOWN, or succeeded without a channel reference.
SELECT refund_no, payment_id, amount_cents, status, channel_refund_no, last_error,
       created_at, channel_completed_at
FROM pay_refunds
WHERE status IN ('PROCESSING', 'UNKNOWN')
   OR (status = 'SUCCEEDED' AND channel_refund_no IS NULL)
ORDER BY id;
