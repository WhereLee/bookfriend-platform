package com.bookfriend.foundation.payment.persistence;

import com.bookfriend.foundation.payment.domain.Payment;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface PaymentMapper {

    String COLUMNS = """
            id, payment_no AS paymentNo, order_id AS orderId, user_id AS userId,
            amount_cents AS amountCents, refunded_cents AS refundedCents, channel, status,
            external_txn_id AS externalTxnId,
            idempotency_key AS idempotencyKey, succeeded_at AS succeededAt,
            failed_reason AS failedReason, version, created_at AS createdAt
            """;

    @Insert("""
            INSERT INTO pay_payments
                (payment_no, order_id, user_id, amount_cents, channel, status, idempotency_key,
                 version, created_at, updated_at)
            VALUES
                (#{paymentNo}, #{orderId}, #{userId}, #{amountCents}, 'MOCK', 'INITIATED',
                 #{idempotencyKey}, 0, #{now}, #{now})
            """)
    void insert(@Param("paymentNo") String paymentNo, @Param("orderId") long orderId,
                @Param("userId") long userId, @Param("amountCents") long amountCents,
                @Param("idempotencyKey") String idempotencyKey, @Param("now") LocalDateTime now);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Select("SELECT " + COLUMNS + " FROM pay_payments WHERE user_id = #{userId} AND idempotency_key = #{key}")
    Payment findByUserAndKey(@Param("userId") long userId, @Param("key") String key);

    @Select("SELECT " + COLUMNS + " FROM pay_payments WHERE id = #{id} FOR UPDATE")
    Payment lockById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + """
             FROM pay_payments
            WHERE order_id = #{orderId} AND status = 'SUCCEEDED'
            ORDER BY id DESC LIMIT 1
            """)
    Payment findSucceededByOrder(long orderId);

    @Select("SELECT " + COLUMNS + " FROM pay_payments WHERE order_id = #{orderId} ORDER BY id DESC")
    java.util.List<Payment> listByOrder(long orderId);

    @Update("""
            UPDATE pay_payments
            SET status = 'SUCCEEDED', external_txn_id = #{externalTxnId}, succeeded_at = #{now},
                version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status = 'INITIATED'
            """)
    int markSucceeded(@Param("id") long id, @Param("externalTxnId") String externalTxnId,
                      @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET status = 'FAILED', failed_reason = #{reason}, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status = 'INITIATED'
            """)
    int markFailed(@Param("id") long id, @Param("reason") String reason, @Param("now") LocalDateTime now);


    @Update("""
            UPDATE pay_payments
            SET refunded_cents = refunded_cents + #{amount}, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status = 'SUCCEEDED'
              AND refunded_cents + #{amount} <= amount_cents
            """)
    int addRefunded(@Param("id") long id, @Param("amount") long amount,
                    @Param("now") LocalDateTime now);
}
