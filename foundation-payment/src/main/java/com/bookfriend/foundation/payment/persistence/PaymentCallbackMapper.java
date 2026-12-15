package com.bookfriend.foundation.payment.persistence;

import com.bookfriend.foundation.payment.domain.PaymentCallbackRecord;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface PaymentCallbackMapper {

    String COLUMNS = """
            id, payment_no AS paymentNo, external_txn_id AS externalTxnId,
            payload_sha256 AS payloadSha256, signature, received_at AS receivedAt,
            applied, amount_cents AS amountCents, callback_status AS callbackStatus,
            reason, raw_payload AS rawPayload, verified,
            signature_timestamp AS signatureTimestamp, signature_nonce AS signatureNonce,
            status, attempt_count AS attemptCount, next_attempt_at AS nextAttemptAt,
            locked_until AS lockedUntil, lease_owner AS leaseOwner, last_error AS lastError,
            processed_at AS processedAt, updated_at AS updatedAt
            """;

    @Insert("""
            INSERT INTO pay_callbacks
                (payment_no, external_txn_id, payload_sha256, signature, raw_payload, verified,
                 signature_timestamp, signature_nonce, received_at, applied, amount_cents,
                 callback_status, reason, status, attempt_count, next_attempt_at, updated_at)
            VALUES
                (#{paymentNo}, #{externalTxnId}, #{payloadSha256}, #{signature}, #{rawPayload}, TRUE,
                 #{signatureTimestamp}, #{signatureNonce}, #{receivedAt}, FALSE, #{amountCents},
                 #{callbackStatus}, #{reason}, 'RECEIVED', 0, #{nextAttemptAt}, #{updatedAt})
            """)
    int insertInbox(@Param("paymentNo") String paymentNo,
                    @Param("externalTxnId") String externalTxnId,
                    @Param("payloadSha256") String payloadSha256,
                    @Param("signature") String signature,
                    @Param("rawPayload") byte[] rawPayload,
                    @Param("signatureTimestamp") long signatureTimestamp,
                    @Param("signatureNonce") String signatureNonce,
                    @Param("receivedAt") LocalDateTime receivedAt,
                    @Param("amountCents") long amountCents,
                    @Param("callbackStatus") String callbackStatus,
                    @Param("reason") String reason,
                    @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                    @Param("updatedAt") LocalDateTime updatedAt);

    @Select("SELECT " + COLUMNS
            + " FROM pay_callbacks WHERE payment_no = #{paymentNo}"
            + " AND external_txn_id = #{externalTxnId}")
    PaymentCallbackRecord findByPaymentAndExternal(@Param("paymentNo") String paymentNo,
                                                   @Param("externalTxnId") String externalTxnId);

    @Select("SELECT " + COLUMNS
            + " FROM pay_callbacks WHERE payment_no = #{paymentNo}"
            + " AND external_txn_id = #{externalTxnId} FOR UPDATE")
    PaymentCallbackRecord lockByPaymentAndExternal(@Param("paymentNo") String paymentNo,
                                                   @Param("externalTxnId") String externalTxnId);

    @Select("SELECT " + COLUMNS + " FROM pay_callbacks WHERE external_txn_id = #{externalTxnId}")
    PaymentCallbackRecord findByExternalTxnId(@Param("externalTxnId") String externalTxnId);

    @Select("SELECT " + COLUMNS
            + " FROM pay_callbacks WHERE external_txn_id = #{externalTxnId} FOR UPDATE")
    PaymentCallbackRecord lockByExternalTxnId(@Param("externalTxnId") String externalTxnId);

    @Select("SELECT " + COLUMNS + " FROM pay_callbacks WHERE id = #{id}")
    PaymentCallbackRecord findById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + " FROM pay_callbacks WHERE id = #{id} FOR UPDATE")
    PaymentCallbackRecord lockById(@Param("id") long id);

    @Select("SELECT " + COLUMNS + " FROM pay_callbacks WHERE id = #{id}")
    PaymentCallbackRecord findAdminById(@Param("id") long id);

    @Select("""
            SELECT id, payment_no AS paymentNo, external_txn_id AS externalTxnId,
                   payload_sha256 AS payloadSha256, signature, received_at AS receivedAt,
                   applied, amount_cents AS amountCents, callback_status AS callbackStatus,
                   reason, raw_payload AS rawPayload, verified,
                   signature_timestamp AS signatureTimestamp, signature_nonce AS signatureNonce,
                   status, attempt_count AS attemptCount, next_attempt_at AS nextAttemptAt,
                   locked_until AS lockedUntil, lease_owner AS leaseOwner,
                   last_error AS lastError, processed_at AS processedAt, updated_at AS updatedAt
            FROM pay_callbacks
            WHERE verified = TRUE AND raw_payload IS NOT NULL
              AND ((status IN ('RECEIVED','RETRY')
                    AND (next_attempt_at IS NULL OR next_attempt_at <= #{now}))
                   OR (status = 'PROCESSING' AND locked_until < #{now}))
            ORDER BY id
            LIMIT #{limit}
            FOR UPDATE SKIP LOCKED
            """)
    List<PaymentCallbackRecord> lockClaimCandidates(@Param("now") LocalDateTime now,
                                                    @Param("limit") int limit);

    @Update("""
            UPDATE pay_callbacks
            SET status = 'DEAD', last_error = 'LEASE_EXPIRED', locked_until = NULL,
                lease_owner = NULL, next_attempt_at = NULL, updated_at = #{now}
            WHERE id = #{id} AND status = 'PROCESSING'
            """)
    int markLeaseExpiredDead(@Param("id") long id, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_callbacks
            SET status = 'PROCESSING', lease_owner = #{leaseOwner}, locked_until = #{lockedUntil},
                attempt_count = attempt_count + 1, updated_at = #{now}
            WHERE id = #{id} AND verified = TRUE AND raw_payload IS NOT NULL
              AND ((status IN ('RECEIVED','RETRY')
                    AND (next_attempt_at IS NULL OR next_attempt_at <= #{now}))
                   OR (status = 'PROCESSING' AND locked_until < #{now}))
            """)
    int claim(@Param("id") long id, @Param("leaseOwner") String leaseOwner,
              @Param("lockedUntil") LocalDateTime lockedUntil,
              @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_callbacks
            SET status = 'PROCESSED', applied = TRUE, processed_at = #{now}, updated_at = #{now},
                last_error = NULL, locked_until = NULL, lease_owner = NULL
            WHERE id = #{id} AND status = 'PROCESSING' AND lease_owner = #{leaseOwner}
            """)
    int markProcessed(@Param("id") long id, @Param("leaseOwner") String leaseOwner,
                      @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_callbacks
            SET status = 'RETRY', last_error = #{lastError}, next_attempt_at = #{nextAttemptAt},
                locked_until = NULL, lease_owner = NULL, updated_at = #{now}
            WHERE id = #{id} AND status = 'PROCESSING' AND lease_owner = #{leaseOwner}
            """)
    int markRetry(@Param("id") long id, @Param("leaseOwner") String leaseOwner,
                  @Param("lastError") String lastError,
                  @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                  @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_callbacks
            SET status = 'DEAD', last_error = #{lastError}, next_attempt_at = NULL,
                locked_until = NULL, lease_owner = NULL, updated_at = #{now}
            WHERE id = #{id} AND status = 'PROCESSING' AND lease_owner = #{leaseOwner}
            """)
    int markDead(@Param("id") long id, @Param("leaseOwner") String leaseOwner,
                 @Param("lastError") String lastError, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE pay_callbacks
            SET status = 'RETRY', attempt_count = 0, next_attempt_at = #{now}, last_error = NULL,
                locked_until = NULL, lease_owner = NULL, updated_at = #{now}
            WHERE id = #{id} AND status = 'DEAD' AND verified = TRUE
            """)
    int replay(@Param("id") long id, @Param("now") LocalDateTime now);

    @Select("<script>SELECT " + COLUMNS
            + " FROM pay_callbacks WHERE 1 = 1"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "<if test='paymentNo != null'> AND payment_no = #{paymentNo}</if>"
            + " ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<PaymentCallbackRecord> searchAdmin(@Param("status") String status,
                                            @Param("paymentNo") String paymentNo,
                                            @Param("limit") int limit,
                                            @Param("offset") long offset);

    @Select("<script>SELECT COUNT(*) FROM pay_callbacks WHERE 1 = 1"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "<if test='paymentNo != null'> AND payment_no = #{paymentNo}</if>"
            + "</script>")
    long countAdmin(@Param("status") String status, @Param("paymentNo") String paymentNo);

    @Select("""
            SELECT MIN(received_at) FROM pay_callbacks
            WHERE verified = TRUE AND status IN ('RECEIVED','RETRY','PROCESSING')
            """)
    LocalDateTime findOldestPendingReceivedAt();

    @Select("""
            SELECT COUNT(*) FROM pay_callbacks
            WHERE verified = TRUE AND status IN ('RECEIVED','RETRY','PROCESSING')
            """)
    long countPending();

    @Select("SELECT COUNT(*) FROM pay_callbacks WHERE verified = TRUE AND status = 'DEAD'")
    long countDead();
}
