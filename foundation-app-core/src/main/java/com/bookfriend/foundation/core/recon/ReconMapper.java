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
