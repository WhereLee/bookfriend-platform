-- Read-only report for historical refund credit-claw drift.
SELECT o.id AS order_id,
       o.status AS order_status,
       o.amount_cents,
       oi.token_amount * o.quantity AS credits_issued,
       p.refunded_cents,
       l.granted_credits,
       l.consumed_credits,
       l.refunded_credits AS actual_clawed,
       CEIL(COALESCE(p.refunded_cents, 0) * COALESCE(oi.token_amount, 0) * o.quantity
            / o.amount_cents) AS expected_clawed
FROM ord_orders o
JOIN wlt_credit_lots l ON l.source_order_id = o.id
JOIN ord_order_items oi ON oi.order_id = o.id
LEFT JOIN pay_payments p
  ON p.order_id = o.id AND p.status = 'SUCCEEDED'
 AND p.id = (
     SELECT MIN(p2.id) FROM pay_payments p2
     WHERE p2.order_id = o.id AND p2.status = 'SUCCEEDED'
 )
WHERE o.amount_cents > 0
  AND l.refunded_credits <> CEIL(COALESCE(p.refunded_cents, 0)
                                 * COALESCE(oi.token_amount, 0) * o.quantity
                                 / o.amount_cents)
ORDER BY o.id;
