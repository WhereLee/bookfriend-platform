package com.bookfriend.foundation.mockpay.persistence;

import com.bookfriend.foundation.mockpay.domain.CallbackDelivery;
import com.bookfriend.foundation.mockpay.domain.ReconCallbackItem;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CallbackDeliveryMapper {

    String COLUMNS = """
            id, event_id AS eventId, event_type AS eventType,
            merchant_payment_no AS merchantPaymentNo, external_txn_id AS externalTxnId,
            target_url AS targetUrl, payload_json AS payloadJson,
            payload_sha256 AS payloadSha256, signature, status,
            attempt_count AS attemptCount, max_attempts AS maxAttempts,
            next_attempt_at AS nextAttemptAt, locked_until AS lockedUntil,
            lease_owner AS leaseOwner, last_error AS lastError,
            created_at AS createdAt, updated_at AS updatedAt, delivered_at AS deliveredAt
            """;

    @Insert("""
            INSERT INTO mp_callback_deliveries
                (event_id, event_type, merchant_payment_no, external_txn_id, target_url,
                 payload_json, payload_sha256, status, attempt_count, max_attempts,
                 next_attempt_at, created_at, updated_at)
            VALUES
                (#{eventId}, #{eventType}, #{merchantPaymentNo}, #{externalTxnId}, #{targetUrl},
                 #{payloadJson}, #{payloadSha256}, 'NEW', 0, #{maxAttempts},
                 #{nextAttemptAt}, #{now}, #{now})
            """)
    int insert(@Param("eventId") String eventId,
               @Param("eventType") String eventType,
               @Param("merchantPaymentNo") String merchantPaymentNo,
               @Param("externalTxnId") String externalTxnId,
               @Param("targetUrl") String targetUrl,
               @Param("payloadJson") String payloadJson,
               @Param("payloadSha256") String payloadSha256,
               @Param("maxAttempts") int maxAttempts,
               @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
               @Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + """
             FROM mp_callback_deliveries
            WHERE (status = 'NEW' AND next_attempt_at <= #{now})
               OR (status = 'PROCESSING' AND locked_until < #{now})
            ORDER BY id ASC
            LIMIT #{limit}
            FOR UPDATE SKIP LOCKED
            """)
    List<CallbackDelivery> lockDue(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Update("""
            UPDATE mp_callback_deliveries
            SET status = 'PROCESSING', attempt_count = attempt_count + 1,
                lease_owner = #{leaseOwner}, locked_until = #{lockedUntil}, updated_at = #{now}
            WHERE id = #{id} AND status IN ('NEW','PROCESSING')
            """)
    int markProcessing(@Param("id") long id, @Param("leaseOwner") String leaseOwner,
                       @Param("lockedUntil") LocalDateTime lockedUntil,
                       @Param("now") LocalDateTime now);

    @Update("""
            UPDATE mp_callback_deliveries
            SET status = 'DEAD', last_error = COALESCE(last_error, #{lastError}),
                locked_until = NULL, lease_owner = NULL, updated_at = #{now}
            WHERE id = #{id} AND status IN ('NEW','PROCESSING')
            """)
    int markDeadOnClaim(@Param("id") long id, @Param("lastError") String lastError,
                        @Param("now") LocalDateTime now);

    @Update("""
            UPDATE mp_callback_deliveries
            SET status = 'DELIVERED', delivered_at = #{now}, last_error = NULL,
                signature = #{signature}, locked_until = NULL, lease_owner = NULL,
                updated_at = #{now}
            WHERE id = #{id} AND status = 'PROCESSING' AND lease_owner = #{leaseOwner}
            """)
    int markDelivered(@Param("id") long id, @Param("leaseOwner") String leaseOwner,
                      @Param("signature") String signature, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE mp_callback_deliveries
            SET status = 'NEW', next_attempt_at = #{nextAttemptAt}, last_error = #{lastError},
                signature = #{signature}, locked_until = NULL, lease_owner = NULL,
                updated_at = #{now}
            WHERE id = #{id} AND status = 'PROCESSING' AND lease_owner = #{leaseOwner}
            """)
    int markRetry(@Param("id") long id, @Param("leaseOwner") String leaseOwner,
                  @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                  @Param("lastError") String lastError, @Param("signature") String signature,
                  @Param("now") LocalDateTime now);

    @Update("""
            UPDATE mp_callback_deliveries
            SET status = 'DEAD', last_error = #{lastError}, signature = #{signature},
                locked_until = NULL, lease_owner = NULL, updated_at = #{now}
            WHERE id = #{id} AND status = 'PROCESSING' AND lease_owner = #{leaseOwner}
            """)
    int markDead(@Param("id") long id, @Param("leaseOwner") String leaseOwner,
                 @Param("lastError") String lastError, @Param("signature") String signature,
                 @Param("now") LocalDateTime now);

    @Select("SELECT COUNT(*) FROM mp_callback_deliveries WHERE status IN ('NEW','PROCESSING')")
    long countPending();

    @Select("SELECT COUNT(*) FROM mp_callback_deliveries WHERE status = 'DEAD'")
    long countDead();

    @Select("<script>SELECT id, event_id AS eventId, event_type AS eventType,"
            + " merchant_payment_no AS paymentNo, external_txn_id AS externalTxnId,"
            + " payload_sha256 AS payloadSha256, status, attempt_count AS attemptCount,"
            + " delivered_at AS deliveredAt, created_at AS createdAt"
            + " FROM mp_callback_deliveries WHERE id &gt; #{afterId}"
            + "<if test='from != null'> AND created_at &gt;= #{from}</if>"
            + " ORDER BY id ASC LIMIT #{limit}</script>")
    List<ReconCallbackItem> reconCallbacks(@Param("from") LocalDateTime from,
                                           @Param("afterId") long afterId,
                                           @Param("limit") int limit);
}
