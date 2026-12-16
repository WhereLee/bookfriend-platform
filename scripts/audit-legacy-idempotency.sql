-- Read-only audit for legacy rows with request_hash = NULL.
-- Classification is advisory: DETERMINISTIC can be backfilled by the offline runner;
-- AMBIGUOUS must not be guessed and stays on the manual list until cutoff.
-- Run with: mysql -N -B foundation < scripts/audit-legacy-idempotency.sql

SELECT '=== summary ===' AS section;

SELECT 'ord_orders' AS table_name, COUNT(*) AS null_request_hash FROM ord_orders WHERE request_hash IS NULL
UNION ALL SELECT 'pay_payments', COUNT(*) FROM pay_payments WHERE request_hash IS NULL
UNION ALL SELECT 'pay_refunds', COUNT(*) FROM pay_refunds WHERE request_hash IS NULL
UNION ALL SELECT 'qt_reservations', COUNT(*) FROM qt_reservations WHERE request_hash IS NULL
UNION ALL SELECT 'qt_usages', COUNT(*) FROM qt_usages WHERE request_hash IS NULL;

SELECT '=== orders ===' AS section;

SELECT o.id AS order_id, o.user_id, o.idempotency_key, o.created_at,
       CASE
         WHEN oi.cnt IS NULL OR oi.cnt <> 1 THEN 'AMBIGUOUS'
         WHEN fa.id IS NOT NULL THEN 'DETERMINISTIC_FLASHSALE'
         WHEN o.expires_at IS NULL THEN 'DETERMINISTIC_NORMAL'
         ELSE 'AMBIGUOUS'
       END AS classification,
       CASE
         WHEN oi.cnt IS NULL OR oi.cnt <> 1 THEN 'order item missing or duplicated'
         WHEN fa.id IS NOT NULL THEN 'flashsale allocation present; override=amount_cents, expiry stored'
         WHEN o.expires_at IS NULL THEN 'normal create; amountOverride=null, expiresAt=null'
         ELSE 'expires_at set without flashsale allocation'
       END AS reason
FROM ord_orders o
LEFT JOIN (SELECT order_id, COUNT(*) AS cnt FROM ord_order_items GROUP BY order_id) oi
       ON oi.order_id = o.id
LEFT JOIN fs_allocations fa ON fa.order_id = o.id
WHERE o.request_hash IS NULL
ORDER BY o.id;

SELECT '=== payments ===' AS section;

SELECT p.id AS payment_id, p.user_id, p.order_id, p.idempotency_key, p.created_at, p.status,
       'AMBIGUOUS' AS classification,
       'pay vs createIntent tag cannot be reconstructed from stored fields' AS reason
FROM pay_payments p
WHERE p.request_hash IS NULL
ORDER BY p.id;

SELECT '=== refunds ===' AS section;

SELECT r.id AS refund_id, r.user_id, r.order_id, r.payment_id, r.idempotency_key, r.created_at,
       CASE
         WHEN r.idempotency_key LIKE 'late-refund:%' AND p.payment_no IS NOT NULL
           THEN 'DETERMINISTIC_LATE_REFUND'
         WHEN r.idempotency_key NOT LIKE 'late-refund:%'
           THEN 'DETERMINISTIC_REFUND'
         ELSE 'AMBIGUOUS'
       END AS classification,
       CASE
         WHEN r.idempotency_key LIKE 'late-refund:%'
           THEN 'hash("late-refund", payment_no, amount_cents)'
         ELSE 'hash("refund", order_id, amount_cents, reason)'
       END AS reason
FROM pay_refunds r
LEFT JOIN pay_payments p ON p.id = r.payment_id
WHERE r.request_hash IS NULL
ORDER BY r.id;

SELECT '=== reservations ===' AS section;

SELECT r.id AS reservation_id, r.user_id, r.idempotency_key, r.created_at, r.status,
       'AMBIGUOUS' AS classification,
       'estimate/provider/model/prompt/max-output inputs are not all stored; manual only' AS reason
FROM qt_reservations r
WHERE r.request_hash IS NULL
ORDER BY r.id;

SELECT '=== usages ===' AS section;

SELECT u.id AS usage_id, u.reservation_no, u.idempotency_key, u.created_at, u.outcome,
       'AMBIGUOUS' AS classification,
       'provider/model command inputs are not reconstructable from stored usage columns; manual only' AS reason
FROM qt_usages u
WHERE u.request_hash IS NULL
ORDER BY u.id;

SELECT '=== legacy postpaid usage user_id NULL (manual mapping template) ===' AS section;

-- Template: map postpaid usages to users from job/session/audit evidence before running
-- UPDATE qt_usages SET user_id = <mapped_user_id> WHERE id = <usage_id> AND user_id IS NULL;
SELECT u.id AS usage_id, u.reservation_no, u.outcome, u.actual_credits, u.unbilled_credits,
       u.created_at, u.user_id,
       CASE WHEN u.user_id IS NULL THEN 'NEEDS_MANUAL_MAPPING' ELSE 'SCOPED' END AS classification
FROM qt_usages u
WHERE u.reservation_no LIKE 'postpaid:%'
ORDER BY u.id;

SELECT '=== usage user scope summary ===' AS section;

SELECT COUNT(*) AS total_usages, SUM(CASE WHEN user_id IS NULL THEN 1 ELSE 0 END) AS null_user_usages
FROM qt_usages;
