package com.bookfriend.foundation.payment.persistence;

import com.bookfriend.foundation.payment.domain.Payment;
import java.time.LocalDateTime;
import java.util.List;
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
            idempotency_key AS idempotencyKey, request_hash AS requestHash,
            succeeded_at AS succeededAt, failed_reason AS failedReason, version,
            created_at AS createdAt,
            channel_payment_no AS channelPaymentNo, channel_pay_url AS channelPayUrl,
            channel_expire_at AS channelExpireAt, channel_status AS channelStatus,
            last_channel_sync_at AS lastChannelSyncAt
            """;

    @Insert("""
            INSERT INTO pay_payments
                (payment_no, order_id, user_id, amount_cents, channel, status, idempotency_key,
                 request_hash, version, created_at, updated_at)
            VALUES
                (#{paymentNo}, #{orderId}, #{userId}, #{amountCents}, 'MOCK', 'INITIATED',
                 #{idempotencyKey}, #{requestHash}, 0, #{now}, #{now})
            """)
    void insert(@Param("paymentNo") String paymentNo, @Param("orderId") long orderId,
                @Param("userId") long userId, @Param("amountCents") long amountCents,
                @Param("idempotencyKey") String idempotencyKey,
                @Param("requestHash") String requestHash, @Param("now") LocalDateTime now);

    @Select("SELECT LAST_INSERT_ID()")
    long lastInsertId();

    @Select("SELECT " + COLUMNS + " FROM pay_payments WHERE id = #{id}")
    Payment findById(long id);

    @Select("SELECT " + COLUMNS + " FROM pay_payments WHERE id = #{id} FOR UPDATE")
    Payment lockById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + " FROM pay_payments WHERE payment_no = #{paymentNo}")
    Payment findByPaymentNo(String paymentNo);

    @Select("SELECT " + COLUMNS + " FROM pay_payments WHERE payment_no = #{paymentNo} FOR UPDATE")
    Payment lockByPaymentNo(String paymentNo);

    @Select("SELECT " + COLUMNS + " FROM pay_payments WHERE user_id = #{userId} AND idempotency_key = #{key}")
    Payment findByUserAndKey(@Param("userId") long userId, @Param("key") String key);

    @Select("SELECT " + COLUMNS
            + " FROM pay_payments WHERE user_id = #{userId} AND idempotency_key = #{key} FOR SHARE")
    Payment findForShareByUserAndKey(@Param("userId") long userId, @Param("key") String key);

    @Select("SELECT " + COLUMNS + """
             FROM pay_payments
            WHERE order_id = #{orderId} AND status = 'SUCCEEDED'
            ORDER BY id ASC LIMIT 1
            """)
    Payment findSucceededByOrder(long orderId);

    @Select("SELECT " + COLUMNS + """
             FROM pay_payments
            WHERE order_id = #{orderId} AND status = 'SUCCEEDED'
            ORDER BY id ASC LIMIT 1 FOR SHARE
            """)
    Payment findSucceededByOrderForShare(long orderId);

    @Select("SELECT " + COLUMNS + """
             FROM pay_payments
            WHERE order_id = #{orderId} AND status IN ('INITIATED','PAYING')
            ORDER BY id ASC LIMIT 1
            """)
    Payment findActiveByOrder(long orderId);

    @Select("SELECT " + COLUMNS + """
             FROM pay_payments
            WHERE order_id = #{orderId} AND status IN ('INITIATED','PAYING')
            ORDER BY id ASC LIMIT 1 FOR SHARE
            """)
    Payment findActiveByOrderForShare(long orderId);

    @Select("SELECT " + COLUMNS + " FROM pay_payments WHERE order_id = #{orderId} ORDER BY id DESC")
    List<Payment> listByOrder(long orderId);

    @Select("SELECT " + COLUMNS + """
             FROM pay_payments
            WHERE user_id = #{userId}
            ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}
            """)
    List<Payment> listByUser(@Param("userId") long userId, @Param("limit") int limit,
                             @Param("offset") long offset);

    @Select("SELECT COUNT(*) FROM pay_payments WHERE user_id = #{userId}")
    long countByUser(long userId);

    @Select("<script>SELECT " + COLUMNS
            + " FROM pay_payments WHERE 1 = 1"
            + "<if test='userId != null'> AND user_id = #{userId}</if>"
            + "<if test='orderId != null'> AND order_id = #{orderId}</if>"
            + "<if test='paymentNo != null'> AND payment_no = #{paymentNo}</if>"
            + "<if test='status != null'> AND status = #{status}</if>"
            + " ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<Payment> searchAdmin(@Param("userId") Long userId, @Param("orderId") Long orderId,
                              @Param("paymentNo") String paymentNo, @Param("status") String status,
                              @Param("limit") int limit, @Param("offset") long offset);

    @Select("<script>SELECT COUNT(*) FROM pay_payments WHERE 1 = 1"
            + "<if test='userId != null'> AND user_id = #{userId}</if>"
            + "<if test='orderId != null'> AND order_id = #{orderId}</if>"
            + "<if test='paymentNo != null'> AND payment_no = #{paymentNo}</if>"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "</script>")
    long countAdmin(@Param("userId") Long userId, @Param("orderId") Long orderId,
                    @Param("paymentNo") String paymentNo, @Param("status") String status);

    @Update("""
            UPDATE pay_payments
            SET status = 'PAYING', version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status = 'INITIATED'
            """)
    int markPaying(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET status = 'INITIATED', version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status = 'PAYING'
            """)
    int revertPayingToInitiated(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET status = 'SUCCEEDED', external_txn_id = #{externalTxnId}, succeeded_at = #{now},
                version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status IN ('INITIATED','PAYING')
            """)
    int markSucceeded(@Param("id") long id, @Param("externalTxnId") String externalTxnId,
                      @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET status = 'SUCCEEDED', external_txn_id = #{externalTxnId}, succeeded_at = #{now},
                version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status IN ('INITIATED','PAYING','FAILED','EXPIRED','CLOSED')
            """)
    int markLateSucceeded(@Param("id") long id, @Param("externalTxnId") String externalTxnId,
                          @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET status = 'FAILED', failed_reason = #{reason}, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status IN ('INITIATED','PAYING')
            """)
    int markFailed(@Param("id") long id, @Param("reason") String reason, @Param("now") LocalDateTime now);

    @Select("""
            SELECT p.id
            FROM pay_payments p
            JOIN ord_orders o ON o.id = p.order_id
            WHERE p.status IN ('INITIATED','PAYING')
              AND (p.created_at < #{cutoff} OR o.status <> 'PENDING_PAYMENT')
            ORDER BY p.id
            LIMIT #{limit}
            """)
    List<Long> findStaleCandidateIds(@Param("cutoff") LocalDateTime cutoff,
                                     @Param("limit") int limit);

    @Update("""
            UPDATE pay_payments
            SET status = 'EXPIRED', failed_reason = 'PAYMENT_TIMEOUT', version = version + 1,
                updated_at = #{now}
            WHERE id = #{id} AND status IN ('INITIATED','PAYING') AND created_at < #{cutoff}
            """)
    int markExpiredIfStale(@Param("id") long id, @Param("cutoff") LocalDateTime cutoff,
                           @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET status = 'CLOSED', failed_reason = 'ORDER_NOT_PAYABLE',
                version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status IN ('INITIATED','PAYING')
            """)
    int markClosedIfActive(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET status = 'CLOSED', failed_reason = 'ORDER_PAID_BY_OTHER',
                version = version + 1, updated_at = #{now}
            WHERE order_id = #{orderId} AND id <> #{exceptId}
              AND status IN ('INITIATED','PAYING')
            """)
    int closeOtherActiveForOrder(@Param("orderId") long orderId,
                                 @Param("exceptId") long exceptId,
                                 @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET status = 'CLOSED', failed_reason = #{reason},
                version = version + 1, updated_at = #{now}
            WHERE order_id = #{orderId} AND status IN ('INITIATED','PAYING')
            """)
    int closeActiveForOrder(@Param("orderId") long orderId, @Param("reason") String reason,
                            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET refunded_cents = refunded_cents + #{amount}, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status = 'SUCCEEDED'
              AND refunded_cents + #{amount} <= amount_cents
            """)
    int addRefunded(@Param("id") long id, @Param("amount") long amount,
                    @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET channel_payment_no = #{channelPaymentNo}, channel_pay_url = #{channelPayUrl},
                channel_expire_at = #{channelExpireAt}, channel_status = #{channelStatus},
                last_channel_sync_at = #{now}, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND channel_payment_no IS NULL
            """)
    int updateChannelIntent(@Param("id") long id,
                            @Param("channelPaymentNo") String channelPaymentNo,
                            @Param("channelPayUrl") String channelPayUrl,
                            @Param("channelExpireAt") LocalDateTime channelExpireAt,
                            @Param("channelStatus") String channelStatus,
                            @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET channel_pay_url = COALESCE(#{channelPayUrl}, channel_pay_url),
                channel_expire_at = COALESCE(#{channelExpireAt}, channel_expire_at),
                channel_status = #{channelStatus}, last_channel_sync_at = #{now},
                version = version + 1, updated_at = #{now}
            WHERE id = #{id}
            """)
    int updateChannelState(@Param("id") long id,
                           @Param("channelPayUrl") String channelPayUrl,
                           @Param("channelExpireAt") LocalDateTime channelExpireAt,
                           @Param("channelStatus") String channelStatus,
                           @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET channel_status = 'REJECTED', last_channel_sync_at = #{now},
                version = version + 1, updated_at = #{now}
            WHERE id = #{id}
            """)
    int markChannelRejected(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_payments
            SET status = 'EXPIRED', channel_status = 'EXPIRED', failed_reason = 'CHANNEL_EXPIRED',
                last_channel_sync_at = #{now}, version = version + 1, updated_at = #{now}
            WHERE id = #{id} AND status IN ('INITIATED','PAYING')
            """)
    int markExpiredByChannel(@Param("id") long id, @Param("now") LocalDateTime now);

    @Select("""
            SELECT id FROM pay_payments
            WHERE status IN ('INITIATED','PAYING') AND channel_payment_no IS NULL
              AND created_at <= #{cutoff}
            ORDER BY id LIMIT #{limit}
            """)
    List<Long> findChannelCreateCandidateIds(@Param("cutoff") LocalDateTime cutoff,
                                             @Param("limit") int limit);

    @Select("""
            SELECT id FROM pay_payments
            WHERE status IN ('INITIATED','PAYING') AND channel_payment_no IS NOT NULL
              AND (last_channel_sync_at IS NULL OR last_channel_sync_at < #{cutoff})
            ORDER BY id LIMIT #{limit}
            """)
    List<Long> findChannelSyncCandidateIds(@Param("cutoff") LocalDateTime cutoff,
                                           @Param("limit") int limit);
}
