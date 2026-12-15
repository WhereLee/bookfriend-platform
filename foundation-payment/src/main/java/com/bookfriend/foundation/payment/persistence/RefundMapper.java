package com.bookfriend.foundation.payment.persistence;

import com.bookfriend.foundation.payment.domain.Refund;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface RefundMapper {

    String COLUMNS = """
            id, refund_no AS refundNo, user_id AS userId, order_id AS orderId, payment_id AS paymentId,
            amount_cents AS amountCents, reason, status, idempotency_key AS idempotencyKey,
            request_hash AS requestHash, succeeded_at AS succeededAt,
            failed_reason AS failedReason, created_at AS createdAt
            """;

    @Insert("""
            INSERT INTO pay_refunds
                (refund_no, user_id, order_id, payment_id, amount_cents, reason, status,
                 idempotency_key, request_hash, created_at, updated_at)
            VALUES
                (#{refundNo}, #{userId}, #{orderId}, #{paymentId}, #{amountCents}, #{reason},
                 'REQUESTED', #{idempotencyKey}, #{requestHash}, #{now}, #{now})
            """)
    void insert(@Param("refundNo") String refundNo, @Param("userId") long userId,
                @Param("orderId") long orderId, @Param("paymentId") long paymentId,
                @Param("amountCents") long amountCents, @Param("reason") String reason,
                @Param("idempotencyKey") String idempotencyKey, @Param("requestHash") String requestHash,
                @Param("now") LocalDateTime now);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Select("SELECT " + COLUMNS + " FROM pay_refunds WHERE user_id = #{userId} AND idempotency_key = #{key}")
    Refund findByUserAndKey(@Param("userId") long userId, @Param("key") String key);





    @Select("SELECT " + COLUMNS + " FROM pay_refunds WHERE user_id = #{userId} AND idempotency_key = #{key} FOR SHARE")
    Refund findForShareByUserAndKey(@Param("userId") long userId, @Param("key") String key);

    @Select("SELECT " + COLUMNS + " FROM pay_refunds WHERE order_id = #{orderId} ORDER BY id DESC")
    java.util.List<Refund> listByOrder(long orderId);

    @Select("""
            SELECT COALESCE(SUM(amount_cents), 0) FROM pay_refunds
            WHERE payment_id = #{paymentId} AND status = 'SUCCEEDED'
            """)
    long sumSucceededByPayment(@Param("paymentId") long paymentId);

    @Select("""
            SELECT COALESCE(SUM(amount_cents), 0) FROM pay_refunds
            WHERE order_id = #{orderId} AND status = 'SUCCEEDED'
            """)
    long sumSucceededByOrder(@Param("orderId") long orderId);

    @Update("""
            UPDATE pay_refunds
            SET status = 'SUCCEEDED', succeeded_at = #{now}, updated_at = #{now}
            WHERE id = #{id} AND status = 'REQUESTED'
            """)
    int markSucceeded(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_refunds
            SET status = 'FAILED', failed_reason = #{reason}, updated_at = #{now}
            WHERE id = #{id} AND status = 'REQUESTED'
            """)
    int markFailed(@Param("id") long id, @Param("reason") String reason, @Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + " FROM pay_refunds WHERE refund_no = #{refundNo}")
    Refund findByRefundNo(String refundNo);

    @Select("SELECT " + COLUMNS + " FROM pay_refunds WHERE user_id = #{userId} ORDER BY id DESC")
    java.util.List<Refund> listByUser(long userId);

    @Select("<script>SELECT " + COLUMNS + " FROM pay_refunds WHERE 1 = 1"
            + "<if test='userId != null'> AND user_id = #{userId}</if>"
            + "<if test='orderId != null'> AND order_id = #{orderId}</if>"
            + "<if test='paymentId != null'> AND payment_id = #{paymentId}</if>"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "<if test='from != null'> AND created_at &gt;= #{from}</if>"
            + "<if test='to != null'> AND created_at &lt;= #{to}</if>"
            + " ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    java.util.List<Refund> searchAdmin(@Param("userId") Long userId,
                                       @Param("orderId") Long orderId,
                                       @Param("paymentId") Long paymentId,
                                       @Param("status") String status,
                                       @Param("from") LocalDateTime from,
                                       @Param("to") LocalDateTime to,
                                       @Param("limit") int limit, @Param("offset") long offset);

    @Select("<script>SELECT COUNT(*) FROM pay_refunds WHERE 1 = 1"
            + "<if test='userId != null'> AND user_id = #{userId}</if>"
            + "<if test='orderId != null'> AND order_id = #{orderId}</if>"
            + "<if test='paymentId != null'> AND payment_id = #{paymentId}</if>"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "<if test='from != null'> AND created_at &gt;= #{from}</if>"
            + "<if test='to != null'> AND created_at &lt;= #{to}</if>"
            + "</script>")
    long countAdmin(@Param("userId") Long userId, @Param("orderId") Long orderId,
                    @Param("paymentId") Long paymentId, @Param("status") String status,
                    @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);
}
