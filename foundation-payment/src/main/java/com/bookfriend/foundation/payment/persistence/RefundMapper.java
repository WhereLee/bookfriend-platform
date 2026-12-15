package com.bookfriend.foundation.payment.persistence;

import com.bookfriend.foundation.payment.domain.Refund;
import java.time.LocalDateTime;
import java.util.List;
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
            failed_reason AS failedReason, created_at AS createdAt,
            channel_refund_no AS channelRefundNo, channel_status AS channelStatus,
            attempt_count AS attemptCount, next_query_at AS nextQueryAt,
            locked_until AS lockedUntil, lease_owner AS leaseOwner, last_error AS lastError,
            channel_requested_at AS channelRequestedAt,
            channel_completed_at AS channelCompletedAt
            """;

    @Insert("""
            INSERT INTO pay_refunds
                (refund_no, user_id, order_id, payment_id, amount_cents, reason, status,
                 idempotency_key, request_hash, next_query_at, created_at, updated_at)
            VALUES
                (#{refundNo}, #{userId}, #{orderId}, #{paymentId}, #{amountCents}, #{reason},
                 'REQUESTED', #{idempotencyKey}, #{requestHash}, #{now}, #{now}, #{now})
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
    List<Refund> listByOrder(long orderId);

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

    @Select("""
            SELECT amount_cents FROM pay_refunds
            WHERE payment_id = #{paymentId} AND status IN ('REQUESTED','PROCESSING','UNKNOWN')
            """)
    List<Long> findInFlightAmountsByPayment(@Param("paymentId") long paymentId);

    @Select("SELECT " + COLUMNS + " FROM pay_refunds WHERE refund_no = #{refundNo}")
    Refund findByRefundNo(String refundNo);

    @Select("SELECT " + COLUMNS + " FROM pay_refunds WHERE refund_no = #{refundNo} FOR UPDATE")
    Refund lockByRefundNo(String refundNo);

    @Select("SELECT " + COLUMNS + " FROM pay_refunds WHERE user_id = #{userId} ORDER BY id DESC")
    List<Refund> listByUser(long userId);

    @Select("<script>SELECT " + COLUMNS + " FROM pay_refunds WHERE 1 = 1"
            + "<if test='userId != null'> AND user_id = #{userId}</if>"
            + "<if test='orderId != null'> AND order_id = #{orderId}</if>"
            + "<if test='paymentId != null'> AND payment_id = #{paymentId}</if>"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "<if test='from != null'> AND created_at &gt;= #{from}</if>"
            + "<if test='to != null'> AND created_at &lt;= #{to}</if>"
            + " ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<Refund> searchAdmin(@Param("userId") Long userId,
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

    @Select("""
            SELECT refund_no FROM pay_refunds
            WHERE (status = 'REQUESTED' OR (status = 'UNKNOWN' AND channel_refund_no IS NULL))
              AND (locked_until IS NULL OR locked_until < #{now})
              AND (next_query_at IS NULL OR next_query_at <= #{now}
                   OR (locked_until IS NOT NULL AND locked_until < #{now}))
            ORDER BY id
            LIMIT #{limit}
            """)
    List<String> findDispatchCandidateRefundNos(@Param("now") LocalDateTime now,
                                                 @Param("limit") int limit);

    @Update("""
            UPDATE pay_refunds
            SET lease_owner = #{owner}, locked_until = #{lockedUntil}
            WHERE refund_no = #{refundNo}
              AND (status = 'REQUESTED' OR (status = 'UNKNOWN' AND channel_refund_no IS NULL))
              AND (locked_until IS NULL OR locked_until < #{now})
              AND (next_query_at IS NULL OR next_query_at <= #{now}
                   OR (locked_until IS NOT NULL AND locked_until < #{now}))
            """)
    int claimForDispatch(@Param("refundNo") String refundNo, @Param("owner") String owner,
                         @Param("lockedUntil") LocalDateTime lockedUntil,
                         @Param("now") LocalDateTime now);

    @Select("""
            SELECT refund_no FROM pay_refunds
            WHERE status IN ('PROCESSING','UNKNOWN') AND channel_refund_no IS NOT NULL
              AND (locked_until IS NULL OR locked_until < #{now})
              AND (next_query_at IS NULL OR next_query_at <= #{now}
                   OR (locked_until IS NOT NULL AND locked_until < #{now}))
            ORDER BY id
            LIMIT #{limit}
            """)
    List<String> findQueryCandidateRefundNos(@Param("now") LocalDateTime now,
                                              @Param("limit") int limit);

    @Update("""
            UPDATE pay_refunds
            SET lease_owner = #{owner}, locked_until = #{lockedUntil}
            WHERE refund_no = #{refundNo}
              AND status IN ('PROCESSING','UNKNOWN') AND channel_refund_no IS NOT NULL
              AND (locked_until IS NULL OR locked_until < #{now})
              AND (next_query_at IS NULL OR next_query_at <= #{now}
                   OR (locked_until IS NOT NULL AND locked_until < #{now}))
            """)
    int claimForQuery(@Param("refundNo") String refundNo, @Param("owner") String owner,
                      @Param("lockedUntil") LocalDateTime lockedUntil,
                      @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_refunds
            SET updated_at = CASE WHEN status = 'UNKNOWN' THEN updated_at ELSE #{now} END,
                status = 'UNKNOWN',
                channel_refund_no = COALESCE(#{channelRefundNo}, channel_refund_no),
                channel_status = COALESCE(#{channelStatus}, channel_status),
                channel_requested_at = COALESCE(channel_requested_at, #{channelRequestedAt}),
                last_error = #{lastError},
                attempt_count = GREATEST(attempt_count, #{attemptCount}),
                next_query_at = #{nextQueryAt},
                locked_until = NULL, lease_owner = NULL
            WHERE refund_no = #{refundNo}
              AND status IN ('REQUESTED','UNKNOWN')
              AND lease_owner = #{owner}
            """)
    int markUnknownForDispatch(@Param("refundNo") String refundNo, @Param("owner") String owner,
                               @Param("lastError") String lastError,
                               @Param("channelStatus") String channelStatus,
                               @Param("channelRefundNo") String channelRefundNo,
                               @Param("channelRequestedAt") LocalDateTime channelRequestedAt,
                               @Param("nextQueryAt") LocalDateTime nextQueryAt,
                               @Param("attemptCount") int attemptCount,
                               @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_refunds
            SET updated_at = CASE WHEN status = 'UNKNOWN' THEN updated_at ELSE #{now} END,
                channel_status = COALESCE(#{channelStatus}, channel_status),
                last_error = #{lastError},
                attempt_count = GREATEST(attempt_count, #{attemptCount}),
                next_query_at = #{nextQueryAt},
                locked_until = NULL, lease_owner = NULL
            WHERE refund_no = #{refundNo}
              AND status IN ('PROCESSING','UNKNOWN')
              AND lease_owner = #{owner}
            """)
    int markQueryRetry(@Param("refundNo") String refundNo, @Param("owner") String owner,
                       @Param("lastError") String lastError,
                       @Param("channelStatus") String channelStatus,
                       @Param("nextQueryAt") LocalDateTime nextQueryAt,
                       @Param("attemptCount") int attemptCount,
                       @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_refunds
            SET status = 'PROCESSING',
                channel_refund_no = COALESCE(#{channelRefundNo}, channel_refund_no),
                channel_status = #{channelStatus},
                channel_requested_at = COALESCE(channel_requested_at, #{channelRequestedAt}),
                last_error = NULL,
                attempt_count = GREATEST(attempt_count, #{attemptCount}),
                next_query_at = #{nextQueryAt},
                locked_until = NULL, lease_owner = NULL,
                updated_at = #{now}
            WHERE refund_no = #{refundNo}
              AND status IN ('REQUESTED','PROCESSING','UNKNOWN')
              AND lease_owner = #{owner}
            """)
    int markProcessing(@Param("refundNo") String refundNo, @Param("owner") String owner,
                       @Param("channelRefundNo") String channelRefundNo,
                       @Param("channelStatus") String channelStatus,
                       @Param("channelRequestedAt") LocalDateTime channelRequestedAt,
                       @Param("nextQueryAt") LocalDateTime nextQueryAt,
                       @Param("attemptCount") int attemptCount,
                       @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_refunds
            SET status = 'FAILED',
                failed_reason = #{failedReason},
                channel_refund_no = COALESCE(#{channelRefundNo}, channel_refund_no),
                channel_status = #{channelStatus},
                channel_completed_at = COALESCE(#{completedAt}, channel_completed_at),
                last_error = #{lastError},
                attempt_count = GREATEST(attempt_count, #{attemptCount}),
                next_query_at = NULL,
                locked_until = NULL, lease_owner = NULL,
                updated_at = #{now}
            WHERE refund_no = #{refundNo}
              AND status IN ('REQUESTED','PROCESSING','UNKNOWN')
              AND lease_owner = #{owner}
            """)
    int markFailed(@Param("refundNo") String refundNo, @Param("owner") String owner,
                   @Param("channelRefundNo") String channelRefundNo,
                   @Param("channelStatus") String channelStatus,
                   @Param("failedReason") String failedReason,
                   @Param("lastError") String lastError,
                   @Param("completedAt") LocalDateTime completedAt,
                   @Param("attemptCount") int attemptCount,
                   @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_refunds
            SET status = CASE WHEN status = 'REQUESTED' THEN 'PROCESSING' ELSE status END,
                channel_refund_no = COALESCE(#{channelRefundNo}, channel_refund_no),
                channel_status = 'SUCCEEDED',
                channel_requested_at = COALESCE(channel_requested_at, #{now}),
                channel_completed_at = COALESCE(#{completedAt}, channel_completed_at),
                last_error = #{lastError},
                attempt_count = GREATEST(attempt_count, #{attemptCount}),
                next_query_at = #{nextQueryAt},
                locked_until = NULL, lease_owner = NULL,
                updated_at = #{now}
            WHERE refund_no = #{refundNo}
              AND status IN ('REQUESTED','PROCESSING','UNKNOWN')
            """)
    int markChannelSuccessPending(@Param("refundNo") String refundNo,
                                  @Param("channelRefundNo") String channelRefundNo,
                                  @Param("completedAt") LocalDateTime completedAt,
                                  @Param("lastError") String lastError,
                                  @Param("nextQueryAt") LocalDateTime nextQueryAt,
                                  @Param("attemptCount") int attemptCount,
                                  @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_refunds
            SET attempt_count = GREATEST(attempt_count, #{attemptCount})
            WHERE refund_no = #{refundNo}
            """)
    int bumpAttemptCount(@Param("refundNo") String refundNo,
                         @Param("attemptCount") int attemptCount);

    @Update("""
            UPDATE pay_refunds
            SET status = 'SUCCEEDED',
                succeeded_at = #{succeededAt},
                failed_reason = NULL,
                channel_refund_no = COALESCE(#{channelRefundNo}, channel_refund_no),
                channel_status = 'SUCCEEDED',
                channel_completed_at = #{completedAt},
                channel_requested_at = COALESCE(channel_requested_at, #{succeededAt}),
                last_error = #{lastError},
                next_query_at = NULL,
                locked_until = NULL, lease_owner = NULL,
                updated_at = #{now}
            WHERE id = #{id}
              AND status IN ('REQUESTED','PROCESSING','UNKNOWN','FAILED')
            """)
    int markSuccess(@Param("id") long id, @Param("channelRefundNo") String channelRefundNo,
                    @Param("succeededAt") LocalDateTime succeededAt,
                    @Param("completedAt") LocalDateTime completedAt,
                    @Param("lastError") String lastError,
                    @Param("now") LocalDateTime now);

    @Select("""
            SELECT COUNT(*) FROM pay_refunds
            WHERE status = 'UNKNOWN' AND updated_at < #{cutoff}
            """)
    long countUnknownAged(@Param("cutoff") LocalDateTime cutoff);

    @Select("""
            SELECT refund_no FROM pay_refunds
            WHERE status = 'UNKNOWN' AND updated_at < #{cutoff}
            ORDER BY id
            LIMIT #{limit}
            """)
    List<String> listUnknownAged(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);
}
