-- 核心对账只读 SQL：与 ReconService.run() 的 23 项检查一一对应（actual 必须等于 expected）。
-- 输出列：name, actual, expected；由 scripts/recon-sql-check.sh 解析。
-- 仅 SELECT，不写入 recon_reports；用于恢复演练/生产只读核对。

SELECT 'tokenEntriesBalanced' AS name,
       (SELECT COALESCE(SUM(CASE WHEN direction = 'C' THEN amount_credits ELSE 0 END), 0)
             - COALESCE(SUM(CASE WHEN direction = 'D' THEN amount_credits ELSE 0 END), 0)
        FROM wlt_token_entries) AS actual,
       0 AS expected
UNION ALL
SELECT 'payEntriesBalanced',
       (SELECT COALESCE(SUM(CASE WHEN direction = 'D' THEN amount_cents ELSE 0 END), 0)
             - COALESCE(SUM(CASE WHEN direction = 'C' THEN amount_cents ELSE 0 END), 0)
        FROM wlt_pay_entries),
       0
UNION ALL
SELECT 'userCreditLiability',
       (SELECT COALESCE(SUM(CASE WHEN direction = 'C' THEN amount_credits ELSE 0 END), 0)
             - COALESCE(SUM(CASE WHEN direction = 'D' THEN amount_credits ELSE 0 END), 0)
        FROM wlt_token_entries WHERE account_code = 'USER_CREDIT'),
       (SELECT COALESCE(SUM(available_credits), 0) FROM wlt_accounts)
UNION ALL
SELECT 'userFrozenLiability',
       (SELECT COALESCE(SUM(CASE WHEN direction = 'C' THEN amount_credits ELSE 0 END), 0)
             - COALESCE(SUM(CASE WHEN direction = 'D' THEN amount_credits ELSE 0 END), 0)
        FROM wlt_token_entries WHERE account_code = 'USER_FROZEN'),
       (SELECT COALESCE(SUM(frozen_credits), 0) FROM wlt_accounts)
UNION ALL
SELECT 'creditLotConsistency',
       (SELECT COALESCE(SUM(granted_credits - consumed_credits - refunded_credits), 0)
        FROM wlt_credit_lots WHERE status = 'ACTIVE'),
       (SELECT COALESCE(SUM(available_credits), 0) + COALESCE(SUM(frozen_credits), 0) FROM wlt_accounts)
UNION ALL
SELECT 'salesPayable',
       (SELECT COALESCE(SUM(CASE WHEN direction = 'C' THEN amount_cents ELSE 0 END), 0)
             - COALESCE(SUM(CASE WHEN direction = 'D' THEN amount_cents ELSE 0 END), 0)
        FROM wlt_pay_entries WHERE account_code = 'SALES_PAYABLE'),
       (SELECT COALESCE(SUM(amount_cents), 0) FROM pay_payments WHERE status = 'SUCCEEDED')
       - (SELECT COALESCE(SUM(amount_cents), 0) FROM pay_refunds WHERE status = 'SUCCEEDED')
UNION ALL
SELECT 'settledReservationUsage',
       (SELECT COUNT(*) FROM qt_usages u
        JOIN qt_reservations r ON r.reservation_no = u.reservation_no
        WHERE r.status = 'SETTLED'),
       (SELECT COUNT(*) FROM qt_reservations WHERE status = 'SETTLED')
UNION ALL
SELECT 'tokenTxnsBalanced',
       (SELECT COUNT(*) FROM (
            SELECT t.id
            FROM wlt_token_txns t
            LEFT JOIN wlt_token_entries e ON e.txn_id = t.id
            GROUP BY t.id
            HAVING COUNT(e.id) = 0
                OR COALESCE(SUM(CASE WHEN e.direction = 'D' THEN e.amount_credits ELSE 0 END), 0)
                <> COALESCE(SUM(CASE WHEN e.direction = 'C' THEN e.amount_credits ELSE 0 END), 0)
        ) broken),
       0
UNION ALL
SELECT 'payTxnsBalanced',
       (SELECT COUNT(*) FROM (
            SELECT t.id
            FROM wlt_pay_txns t
            LEFT JOIN wlt_pay_entries e ON e.txn_id = t.id
            GROUP BY t.id
            HAVING COUNT(e.id) = 0
                OR COALESCE(SUM(CASE WHEN e.direction = 'D' THEN e.amount_cents ELSE 0 END), 0)
                <> COALESCE(SUM(CASE WHEN e.direction = 'C' THEN e.amount_cents ELSE 0 END), 0)
        ) broken),
       0
UNION ALL
SELECT 'unscopedLedgerTransactions',
       (SELECT COUNT(*) FROM wlt_token_txns WHERE user_id IS NULL)
       + (SELECT COUNT(*) FROM wlt_pay_txns WHERE user_id IS NULL),
       0
UNION ALL
SELECT 'usageUserScoped',
       (SELECT COUNT(*) FROM qt_usages WHERE user_id IS NULL),
       0
UNION ALL
SELECT 'refundClawConsistency',
       (SELECT COUNT(*) FROM (
            SELECT o.id,
                   l.refunded_credits AS clawed,
                   CEIL(COALESCE(p.refunded_cents, 0)
                        * COALESCE(oi.token_amount, 0) * o.quantity / o.amount_cents) AS expected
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
        ) broken
        WHERE clawed <> expected),
       0
UNION ALL
SELECT 'userCreditLedgerConsistency',
       (SELECT COUNT(*) FROM (
            SELECT a.user_id
            FROM wlt_accounts a
            LEFT JOIN (
                SELECT t.user_id,
                       SUM(CASE WHEN e.direction = 'C' THEN e.amount_credits
                                ELSE -e.amount_credits END) AS ledger_balance
                FROM wlt_token_txns t
                JOIN wlt_token_entries e ON e.txn_id = t.id
                WHERE e.account_code = 'USER_CREDIT' AND t.user_id IS NOT NULL
                GROUP BY t.user_id
            ) led ON led.user_id = a.user_id
            WHERE a.available_credits <> COALESCE(led.ledger_balance, 0)
        ) broken),
       0
UNION ALL
SELECT 'userFrozenLedgerConsistency',
       (SELECT COUNT(*) FROM (
            SELECT a.user_id
            FROM wlt_accounts a
            LEFT JOIN (
                SELECT t.user_id,
                       SUM(CASE WHEN e.direction = 'C' THEN e.amount_credits
                                ELSE -e.amount_credits END) AS ledger_balance
                FROM wlt_token_txns t
                JOIN wlt_token_entries e ON e.txn_id = t.id
                WHERE e.account_code = 'USER_FROZEN' AND t.user_id IS NOT NULL
                GROUP BY t.user_id
            ) led ON led.user_id = a.user_id
            WHERE a.frozen_credits <> COALESCE(led.ledger_balance, 0)
        ) broken),
       0
UNION ALL
SELECT 'userCreditLotConsistency',
       (SELECT COUNT(*) FROM (
            SELECT a.user_id
            FROM wlt_accounts a
            LEFT JOIN (
                SELECT user_id,
                       SUM(granted_credits - consumed_credits - refunded_credits) AS remaining
                FROM wlt_credit_lots
                GROUP BY user_id
            ) l ON l.user_id = a.user_id
            WHERE a.available_credits + a.frozen_credits <> COALESCE(l.remaining, 0)
            UNION ALL
            SELECT l.user_id
            FROM wlt_credit_lots l
            LEFT JOIN wlt_accounts a ON a.user_id = l.user_id
            WHERE a.user_id IS NULL
        ) broken),
       0
UNION ALL
SELECT 'creditLotStatusConsistency',
       (SELECT COUNT(*) FROM wlt_credit_lots
        WHERE granted_credits < 0 OR consumed_credits < 0 OR refunded_credits < 0
           OR granted_credits - consumed_credits - refunded_credits < 0
           OR (status = 'ACTIVE'
               AND granted_credits - consumed_credits - refunded_credits <= 0)
           OR (status <> 'ACTIVE'
               AND granted_credits - consumed_credits - refunded_credits <> 0)),
       0
UNION ALL
SELECT 'orderPaymentLedgerConsistency',
       (SELECT COUNT(*) FROM (
            SELECT o.id,
                   COALESCE(tx.ledger_net, 0) AS ledger_net,
                   COALESCE(p.business_net, 0) - COALESCE(r.business_net, 0) AS business_net,
                   COALESCE(tc.txn_count, 0) AS txn_count,
                   COALESCE(p.succeeded_count, 0) + COALESCE(r.succeeded_count, 0) AS business_count
            FROM ord_orders o
            LEFT JOIN (
                SELECT t.ref_id AS order_id,
                       SUM(CASE WHEN t.type = 'PAYMENT' AND e.account_code = 'PAY_CLEARING' AND e.direction = 'D' THEN e.amount_cents
                                WHEN t.type = 'REFUND' AND e.account_code = 'PAY_CLEARING' AND e.direction = 'C' THEN -e.amount_cents
                                ELSE 0 END) AS ledger_net
                FROM wlt_pay_txns t
                JOIN wlt_pay_entries e ON e.txn_id = t.id
                WHERE t.ref_type = 'order'
                GROUP BY t.ref_id
            ) tx ON tx.order_id = o.id
            LEFT JOIN (
                SELECT ref_id AS order_id, COUNT(*) AS txn_count
                FROM wlt_pay_txns
                WHERE ref_type = 'order'
                GROUP BY ref_id
            ) tc ON tc.order_id = o.id
            LEFT JOIN (
                SELECT order_id, SUM(amount_cents) AS business_net, COUNT(*) AS succeeded_count
                FROM pay_payments
                WHERE status = 'SUCCEEDED'
                GROUP BY order_id
            ) p ON p.order_id = o.id
            LEFT JOIN (
                SELECT order_id, SUM(amount_cents) AS business_net, COUNT(*) AS succeeded_count
                FROM pay_refunds
                WHERE status = 'SUCCEEDED'
                GROUP BY order_id
            ) r ON r.order_id = o.id
        ) broken
        WHERE ledger_net <> business_net OR txn_count <> business_count),
       0
UNION ALL
SELECT 'usageDetailConsistency',
       (SELECT COUNT(*) FROM qt_reservations r
        LEFT JOIN qt_usages u ON u.reservation_no = r.reservation_no
        WHERE (r.status = 'SETTLED' AND u.id IS NULL)
           OR (u.id IS NOT NULL
               AND (u.actual_credits <> r.actual_credits
                    OR u.unbilled_credits <> r.unbilled_credits
                    OR u.written_off_credits <> r.written_off_credits))),
       0
UNION ALL
SELECT 'usagePriceConsistency',
       (SELECT COUNT(*) FROM qt_usages u
        WHERE (u.pricing_rule_id IS NOT NULL
               OR u.input_credits_per_k IS NOT NULL
               OR u.output_credits_per_k IS NOT NULL
               OR u.reasoning_credits_per_k IS NOT NULL
               OR u.cached_credits_per_k IS NOT NULL)
          AND (u.pricing_rule_id IS NULL
               OR u.input_credits_per_k IS NULL
               OR u.output_credits_per_k IS NULL
               OR u.reasoning_credits_per_k IS NULL
               OR u.cached_credits_per_k IS NULL
               OR u.actual_credits + u.unbilled_credits + u.written_off_credits <>
                  CEIL((u.prompt_tokens * u.input_credits_per_k
                      + u.completion_tokens * u.output_credits_per_k
                      + u.reasoning_tokens * u.reasoning_credits_per_k
                      + u.cached_tokens * u.cached_credits_per_k) / 1000))),
       0
UNION ALL
SELECT 'unbilledWriteOffConsistency',
       (SELECT COUNT(*) FROM (
            SELECT (
                (SELECT COALESCE(SUM(written_off_credits), 0) FROM qt_usages)
                - (SELECT COALESCE(SUM(amount_credits), 0) FROM wlt_unbilled_adjustments)
            ) AS diff
        ) t WHERE diff <> 0),
       0
UNION ALL
SELECT 'reservationUsagePricingConsistency',
       (SELECT COUNT(*) FROM qt_usages u
        JOIN qt_reservations r ON r.reservation_no = u.reservation_no
        WHERE r.pricing_rule_id IS NOT NULL
          AND (u.pricing_rule_id IS NULL
               OR u.pricing_rule_id <> r.pricing_rule_id
               OR r.input_credits_per_k IS NULL
               OR r.output_credits_per_k IS NULL
               OR r.reasoning_credits_per_k IS NULL
               OR r.cached_credits_per_k IS NULL
               OR u.input_credits_per_k IS NULL
               OR u.output_credits_per_k IS NULL
               OR u.reasoning_credits_per_k IS NULL
               OR u.cached_credits_per_k IS NULL
               OR u.input_credits_per_k <> r.input_credits_per_k
               OR u.output_credits_per_k <> r.output_credits_per_k
               OR u.reasoning_credits_per_k <> r.reasoning_credits_per_k
               OR u.cached_credits_per_k <> r.cached_credits_per_k)),
       0
UNION ALL
SELECT 'duplicateReservationUsage',
       (SELECT COUNT(*) FROM (
            SELECT reservation_no FROM qt_usages
            GROUP BY reservation_no HAVING COUNT(*) > 1
        ) broken),
       0
UNION ALL
SELECT 'expiredUnreportedReservations',
       (SELECT COUNT(*) FROM qt_reservations r
        LEFT JOIN qt_usages u ON u.reservation_no = r.reservation_no
        WHERE r.status IN ('EXPIRED', 'RELEASED') AND u.id IS NULL
          AND r.settled_at IS NOT NULL
          AND r.settled_at < (NOW(3) - INTERVAL 10 MINUTE)),
       0;
