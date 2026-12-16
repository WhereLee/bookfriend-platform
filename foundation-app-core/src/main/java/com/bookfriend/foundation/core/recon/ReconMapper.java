package com.bookfriend.foundation.core.recon;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ReconMapper {

    @Select("""
            SELECT COALESCE(SUM(CASE WHEN direction = 'C' THEN amount_credits ELSE 0 END), 0)
                 - COALESCE(SUM(CASE WHEN direction = 'D' THEN amount_credits ELSE 0 END), 0)
            FROM wlt_token_entries WHERE account_code = #{code}
            """)
    long tokenBalance(String code);

    @Select("""
            SELECT COALESCE(SUM(CASE WHEN direction = 'C' THEN amount_credits ELSE 0 END), 0)
                 - COALESCE(SUM(CASE WHEN direction = 'D' THEN amount_credits ELSE 0 END), 0)
            FROM wlt_token_entries
            """)
    long tokenImbalance();

    @Select("""
            SELECT COALESCE(SUM(CASE WHEN direction = 'D' THEN amount_cents ELSE 0 END), 0)
                 - COALESCE(SUM(CASE WHEN direction = 'C' THEN amount_cents ELSE 0 END), 0)
            FROM wlt_pay_entries
            """)
    long payImbalance();

    @Select("""
            SELECT COALESCE(SUM(CASE WHEN direction = 'C' THEN amount_cents ELSE 0 END), 0)
                 - COALESCE(SUM(CASE WHEN direction = 'D' THEN amount_cents ELSE 0 END), 0)
            FROM wlt_pay_entries WHERE account_code = #{code}
            """)
    long payCreditMinusDebit(String code);

    @Select("SELECT COALESCE(SUM(available_credits), 0) FROM wlt_accounts")
    long availableTotal();

    @Select("SELECT COALESCE(SUM(frozen_credits), 0) FROM wlt_accounts")
    long frozenTotal();

    @Select("""
            SELECT COALESCE(SUM(granted_credits - consumed_credits - refunded_credits), 0)
            FROM wlt_credit_lots WHERE status = 'ACTIVE'
            """)
    long lotRemaining();

    @Select("SELECT COALESCE(SUM(amount_cents), 0) FROM pay_payments WHERE status = 'SUCCEEDED'")
    long paymentsSucceeded();

    @Select("SELECT COALESCE(SUM(amount_cents), 0) FROM pay_refunds WHERE status = 'SUCCEEDED'")
    long refundsSucceeded();

    @Select("SELECT COUNT(*) FROM qt_reservations WHERE status = 'SETTLED'")
    long settledReservations();

    @Select("""
            SELECT COUNT(*) FROM qt_usages u
            JOIN qt_reservations r ON r.reservation_no = u.reservation_no
            WHERE r.status = 'SETTLED'
            """)
    long settledUsages();

    @Select("""
            SELECT COUNT(*) FROM (
                SELECT t.id
                FROM wlt_token_txns t
                LEFT JOIN wlt_token_entries e ON e.txn_id = t.id
                GROUP BY t.id
                HAVING COUNT(e.id) = 0
                    OR COALESCE(SUM(CASE WHEN e.direction = 'D' THEN e.amount_credits ELSE 0 END), 0)
                    <> COALESCE(SUM(CASE WHEN e.direction = 'C' THEN e.amount_credits ELSE 0 END), 0)
            ) broken
            """)
    long tokenTxnImbalanceCount();

    @Select("""
            SELECT COUNT(*) FROM (
                SELECT t.id
                FROM wlt_pay_txns t
                LEFT JOIN wlt_pay_entries e ON e.txn_id = t.id
                GROUP BY t.id
                HAVING COUNT(e.id) = 0
                    OR COALESCE(SUM(CASE WHEN e.direction = 'D' THEN e.amount_cents ELSE 0 END), 0)
                    <> COALESCE(SUM(CASE WHEN e.direction = 'C' THEN e.amount_cents ELSE 0 END), 0)
            ) broken
            """)
    long payTxnImbalanceCount();

    @Select("""
            SELECT (SELECT COUNT(*) FROM wlt_token_txns WHERE user_id IS NULL)
                 + (SELECT COUNT(*) FROM wlt_pay_txns WHERE user_id IS NULL)
            """)
    long unscopedLedgerTxnCount();

    @Select("SELECT COUNT(*) FROM qt_usages WHERE user_id IS NULL")
    long unscopedUsageCount();

    @Select("""
            SELECT COUNT(*) FROM (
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
            WHERE clawed <> expected
            """)
    long refundClawMismatchCount();

    @Select("""
            SELECT COUNT(*) FROM (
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
            ) broken
            """)
    long userLotMismatchCount();

    @Select("""
            SELECT COUNT(*) FROM wlt_credit_lots
            WHERE granted_credits < 0 OR consumed_credits < 0 OR refunded_credits < 0
               OR granted_credits - consumed_credits - refunded_credits < 0
               OR (status = 'ACTIVE'
                   AND granted_credits - consumed_credits - refunded_credits <= 0)
               OR (status <> 'ACTIVE'
                   AND granted_credits - consumed_credits - refunded_credits <> 0)
            """)
    long lotStatusMismatchCount();

    @Select("""
            SELECT COUNT(*) FROM (
                SELECT o.id,
                       COALESCE((
                           SELECT SUM(e.amount_cents)
                           FROM wlt_pay_txns t
                           JOIN wlt_pay_entries e ON e.txn_id = t.id
                           WHERE t.ref_type = 'order' AND t.ref_id = o.id
                             AND t.type = 'PAYMENT'
                             AND e.account_code = 'PAY_CLEARING' AND e.direction = 'D'
                       ), 0) - COALESCE((
                           SELECT SUM(e.amount_cents)
                           FROM wlt_pay_txns t
                           JOIN wlt_pay_entries e ON e.txn_id = t.id
                           WHERE t.ref_type = 'order' AND t.ref_id = o.id
                             AND t.type = 'REFUND'
                             AND e.account_code = 'PAY_CLEARING' AND e.direction = 'C'
                       ), 0) AS ledger_net,
                       COALESCE((
                           SELECT SUM(p.amount_cents) FROM pay_payments p
                           WHERE p.order_id = o.id AND p.status = 'SUCCEEDED'
                       ), 0) - COALESCE((
                           SELECT SUM(r.amount_cents) FROM pay_refunds r
                           WHERE r.order_id = o.id AND r.status = 'SUCCEEDED'
                       ), 0) AS business_net,
                       (SELECT COUNT(*) FROM wlt_pay_txns t
                        WHERE t.ref_type = 'order' AND t.ref_id = o.id) AS txn_count,
                       (SELECT COUNT(*) FROM pay_payments p
                        WHERE p.order_id = o.id AND p.status = 'SUCCEEDED')
                       + (SELECT COUNT(*) FROM pay_refunds r
                          WHERE r.order_id = o.id AND r.status = 'SUCCEEDED') AS business_count
                FROM ord_orders o
            ) broken
            WHERE ledger_net <> business_net OR txn_count <> business_count
            """)
    long orderPaymentLedgerMismatchCount();

    @Select("""
            SELECT COUNT(*) FROM (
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
            ) broken
            """)
    long userCreditLedgerMismatchCount();

    @Select("""
            SELECT COUNT(*) FROM (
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
            ) broken
            """)
    long userFrozenLedgerMismatchCount();

    @Select("""
            SELECT COUNT(*) FROM qt_reservations r
            LEFT JOIN qt_usages u ON u.reservation_no = r.reservation_no
            WHERE (r.status = 'SETTLED' AND u.id IS NULL)
               OR (u.id IS NOT NULL
                   AND (u.actual_credits <> r.actual_credits
                        OR u.unbilled_credits <> r.unbilled_credits
                        OR u.written_off_credits <> r.written_off_credits))
            """)
    long usageDetailMismatchCount();

    @Select("""
            SELECT COUNT(*) FROM qt_reservations r
            LEFT JOIN qt_usages u ON u.reservation_no = r.reservation_no
            WHERE r.status IN ('EXPIRED','RELEASED') AND u.id IS NULL
              AND r.settled_at IS NOT NULL AND r.settled_at < #{cutoff}
            """)
    long expiredUnreportedReservationCount(
            @Param("cutoff") java.time.LocalDateTime cutoff);

    @Select("""
            SELECT COUNT(*) FROM qt_usages u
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
                          + u.cached_tokens * u.cached_credits_per_k) / 1000))
            """)
    long usagePriceMismatchCount();

    @Select("""
            SELECT COUNT(*) FROM (
                SELECT (
                    (SELECT COALESCE(SUM(written_off_credits), 0) FROM qt_usages)
                    - (SELECT COALESCE(SUM(amount_credits), 0) FROM wlt_unbilled_adjustments)
                ) AS diff
            ) t WHERE diff <> 0
            """)
    long unbilledWriteOffMismatchCount();

    @Select("""
            SELECT COUNT(*) FROM qt_usages u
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
                   OR u.cached_credits_per_k <> r.cached_credits_per_k)
            """)
    long reservationUsagePricingMismatchCount();

    @Select("""
            SELECT COUNT(*) FROM (
                SELECT reservation_no FROM qt_usages
                GROUP BY reservation_no HAVING COUNT(*) > 1
            ) broken
            """)
    long duplicateReservationUsageCount();

    @Insert("""
            INSERT INTO recon_reports (run_at, scope, diff_json, status, created_at)
            VALUES (#{runAt}, #{scope}, #{diffJson}, #{status}, #{runAt})
            """)
    void insert(@Param("runAt") java.time.LocalDateTime runAt,
                @Param("scope") String scope, @Param("diffJson") String diffJson,
                @Param("status") String status);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Select("SELECT status FROM recon_reports ORDER BY id DESC LIMIT 1")
    String latestStatus();
}
