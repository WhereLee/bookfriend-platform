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
                HAVING COALESCE(SUM(CASE WHEN e.direction = 'D' THEN e.amount_credits ELSE 0 END), 0)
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
                HAVING COALESCE(SUM(CASE WHEN e.direction = 'D' THEN e.amount_cents ELSE 0 END), 0)
                    <> COALESCE(SUM(CASE WHEN e.direction = 'C' THEN e.amount_cents ELSE 0 END), 0)
            ) broken
            """)
    long payTxnImbalanceCount();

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
            SELECT COUNT(*) FROM (
                SELECT a.user_id
                FROM wlt_accounts a
                LEFT JOIN wlt_credit_lots l ON l.user_id = a.user_id AND l.status = 'ACTIVE'
                GROUP BY a.user_id, a.available_credits, a.frozen_credits
                HAVING a.available_credits + a.frozen_credits
                       <> COALESCE(SUM(l.granted_credits - l.consumed_credits - l.refunded_credits), 0)
            ) broken
            """)
    long userLotMismatchCount();

    @Select("""
            SELECT COUNT(*) FROM qt_reservations r
            LEFT JOIN qt_usages u ON u.reservation_no = r.reservation_no
            WHERE (r.status = 'SETTLED' AND u.id IS NULL)
               OR (u.id IS NOT NULL
                   AND (u.actual_credits <> r.actual_credits
                        OR u.unbilled_credits <> r.unbilled_credits))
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
