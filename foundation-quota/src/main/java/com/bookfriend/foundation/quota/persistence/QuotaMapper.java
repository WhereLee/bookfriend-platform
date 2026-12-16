package com.bookfriend.foundation.quota.persistence;

import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.domain.UsageRecord;
import com.bookfriend.foundation.quota.domain.UsageSnapshot;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface QuotaMapper {

    String COLUMNS = """
            id, reservation_no AS reservationNo, user_id AS userId, session_id AS sessionId,
            client_message_id AS clientMessageId, job_type AS jobType,
            reserved_credits AS reservedCredits, actual_credits AS actualCredits,
            unbilled_credits AS unbilledCredits, status, usage_json AS usageJson,
            idempotency_key AS idempotencyKey, request_hash AS requestHash,
            pricing_rule_id AS pricingRuleId,
            input_credits_per_k AS inputCreditsPerK,
            output_credits_per_k AS outputCreditsPerK,
            reasoning_credits_per_k AS reasoningCreditsPerK,
            cached_credits_per_k AS cachedCreditsPerK,
            lease_started_at AS leaseStartedAt, max_lease_at AS maxLeaseAt,
            renew_count AS renewCount,
            expires_at AS expiresAt, settled_at AS settledAt, created_at AS createdAt
            """;

    @Insert("""
            INSERT INTO qt_reservations
                (reservation_no, user_id, session_id, client_message_id, job_type,
                 reserved_credits, actual_credits, unbilled_credits, status,
                 usage_json, idempotency_key, request_hash, pricing_rule_id,
                 input_credits_per_k, output_credits_per_k, reasoning_credits_per_k,
                 cached_credits_per_k,
                 lease_started_at, max_lease_at, renew_count, expires_at,
                 created_at, updated_at)
            VALUES
                (#{reservationNo}, #{userId}, #{sessionId}, #{clientMessageId}, #{jobType},
                 #{reservedCredits}, 0, 0, 'RESERVED', NULL, #{idempotencyKey}, #{requestHash},
                 #{pricingRuleId}, #{inputCreditsPerK}, #{outputCreditsPerK},
                 #{reasoningCreditsPerK}, #{cachedCreditsPerK},
                 #{now}, #{maxLeaseAt}, 0, #{expiresAt}, #{now}, #{now})
            """)
    void insert(@Param("reservationNo") String reservationNo, @Param("userId") long userId,
                @Param("sessionId") String sessionId,
                @Param("clientMessageId") String clientMessageId,
                @Param("jobType") String jobType, @Param("reservedCredits") long reservedCredits,
                @Param("idempotencyKey") String idempotencyKey,
                @Param("requestHash") String requestHash,
                @Param("pricingRuleId") Long pricingRuleId,
                @Param("inputCreditsPerK") Long inputCreditsPerK,
                @Param("outputCreditsPerK") Long outputCreditsPerK,
                @Param("reasoningCreditsPerK") Long reasoningCreditsPerK,
                @Param("cachedCreditsPerK") Long cachedCreditsPerK,
                @Param("maxLeaseAt") LocalDateTime maxLeaseAt,
                @Param("expiresAt") LocalDateTime expiresAt, @Param("now") LocalDateTime now);

    @Select("SELECT " + COLUMNS + " FROM qt_reservations WHERE reservation_no = #{no}")
    Reservation findByNo(String no);

    @Select("SELECT " + COLUMNS + " FROM qt_reservations WHERE reservation_no = #{no} FOR UPDATE")
    Reservation lockByNo(String no);

    @Select("SELECT " + COLUMNS + " FROM qt_reservations WHERE reservation_no = #{no} FOR SHARE")
    Reservation findForShareByNo(String no);

    @Select("SELECT " + COLUMNS + " FROM qt_reservations WHERE idempotency_key = #{key}")
    Reservation findByKey(String key);

    @Select("SELECT " + COLUMNS + " FROM qt_reservations WHERE idempotency_key = #{key} FOR SHARE")
    Reservation findForShareByKey(String key);

    @Select("SELECT " + COLUMNS + """
             FROM qt_reservations
            WHERE user_id = #{userId}
              AND status IN ('RESERVED','RELEASED','EXPIRED')
            ORDER BY id
            FOR SHARE
            """)
    List<Reservation> lockOpenByUser(long userId);

    @Select("SELECT " + COLUMNS + """
             FROM qt_reservations
            WHERE status = 'RESERVED' AND expires_at <= #{now}
            ORDER BY id LIMIT #{limit}
            """)
    List<Reservation> findExpired(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Select("SELECT " + COLUMNS + """
             FROM qt_reservations
            WHERE user_id = #{userId} AND unbilled_credits > 0
            ORDER BY id
            FOR UPDATE
            """)
    List<Reservation> lockUnbilledByUser(long userId);

    @Select("""
            SELECT id, reservation_no AS reservationNo, actual_credits AS actualCredits,
                   unbilled_credits AS unbilledCredits, request_hash AS requestHash
            FROM qt_usages
            WHERE user_id = #{userId}
              AND reservation_no LIKE 'postpaid:%'
              AND unbilled_credits > 0
            ORDER BY id
            FOR UPDATE
            """)
    List<UsageRecord> lockPostpaidUnbilledByUser(long userId);

    @Update("""
            UPDATE qt_reservations
            SET actual_credits = actual_credits + #{amount},
                unbilled_credits = unbilled_credits - #{amount},
                updated_at = #{now}
            WHERE reservation_no = #{no} AND unbilled_credits >= #{amount}
            """)
    int collectUnbilled(@Param("no") String no, @Param("amount") long amount,
                        @Param("now") LocalDateTime now);

    @Update("""
            UPDATE qt_usages
            SET actual_credits = actual_credits + #{amount},
                unbilled_credits = unbilled_credits - #{amount}
            WHERE reservation_no = #{no} AND unbilled_credits >= #{amount}
            """)
    int collectUsageUnbilled(@Param("no") String no, @Param("amount") long amount);

    @Update("""
            UPDATE qt_reservations
            SET status = 'SETTLED', actual_credits = #{actual}, unbilled_credits = #{unbilled},
                usage_json = #{usageJson}, settled_at = #{now}, updated_at = #{now}
            WHERE reservation_no = #{no} AND status = 'RESERVED'
            """)
    int markSettled(@Param("no") String no, @Param("actual") long actual,
                    @Param("unbilled") long unbilled, @Param("usageJson") String usageJson,
                    @Param("now") LocalDateTime now);

    @Update("""
            UPDATE qt_reservations
            SET status = #{status}, settled_at = #{now}, updated_at = #{now}
            WHERE reservation_no = #{no} AND status = 'RESERVED'
            """)
    int markReleased(@Param("no") String no, @Param("status") String status,
                     @Param("now") LocalDateTime now);

    @Update("""
            UPDATE qt_reservations
            SET status = 'EXPIRED', settled_at = #{now}, updated_at = #{now}
            WHERE reservation_no = #{no} AND status = 'RESERVED' AND expires_at <= #{now}
            """)
    int markExpiredIfDue(@Param("no") String no, @Param("now") LocalDateTime now);

    @Update("""
            UPDATE qt_reservations
            SET expires_at = #{expiresAt}, renew_count = renew_count + 1, updated_at = #{now}
            WHERE reservation_no = #{no} AND status = 'RESERVED'
              AND renew_count < #{maxRenewals}
              AND max_lease_at >= #{now}
            """)
    int renewLease(@Param("no") String no, @Param("expiresAt") LocalDateTime expiresAt,
                   @Param("now") LocalDateTime now,
                   @Param("maxRenewals") int maxRenewals);

    @Update("""
            UPDATE qt_reservations
            SET actual_credits = actual_credits + #{billed},
                unbilled_credits = unbilled_credits + #{unbilled},
                usage_json = #{usageJson}, updated_at = #{now}
            WHERE reservation_no = #{no} AND status IN ('RELEASED','EXPIRED')
            """)
    int addLateUsage(@Param("no") String no, @Param("billed") long billed,
                     @Param("unbilled") long unbilled,
                     @Param("usageJson") String usageJson, @Param("now") LocalDateTime now);

    @Insert("""
            INSERT INTO qt_usages
                (reservation_no, user_id, outcome, prompt_tokens, completion_tokens, reasoning_tokens,
                 cached_tokens, cache_miss_tokens, llm_calls, tool_calls, web_calls, job_type,
                 actual_credits, unbilled_credits, reported_at, idempotency_key, request_hash,
                 pricing_rule_id, input_credits_per_k, output_credits_per_k,
                 reasoning_credits_per_k, cached_credits_per_k, source, source_request_id,
                 created_at)
            VALUES
                (#{reservationNo}, #{userId}, #{outcome}, #{promptTokens}, #{completionTokens},
                 #{reasoningTokens}, #{cachedTokens}, #{cacheMissTokens}, #{llmCalls},
                 #{toolCalls}, #{webCalls}, #{jobType}, #{actualCredits}, #{unbilledCredits},
                 #{reportedAt}, #{idempotencyKey}, #{requestHash}, #{pricingRuleId},
                 #{inputCreditsPerK}, #{outputCreditsPerK}, #{reasoningCreditsPerK},
                 #{cachedCreditsPerK}, #{source}, #{sourceRequestId}, #{now})
            """)
    void insertUsage(@Param("reservationNo") String reservationNo,
                     @Param("userId") long userId,
                     @Param("outcome") String outcome,
                     @Param("promptTokens") long promptTokens,
                     @Param("completionTokens") long completionTokens,
                     @Param("reasoningTokens") long reasoningTokens,
                     @Param("cachedTokens") long cachedTokens,
                     @Param("cacheMissTokens") long cacheMissTokens,
                     @Param("llmCalls") int llmCalls, @Param("toolCalls") int toolCalls,
                     @Param("webCalls") int webCalls, @Param("jobType") String jobType,
                     @Param("actualCredits") long actualCredits,
                     @Param("unbilledCredits") long unbilledCredits,
                     @Param("reportedAt") LocalDateTime reportedAt,
                     @Param("idempotencyKey") String idempotencyKey,
                     @Param("requestHash") String requestHash,
                     @Param("pricingRuleId") Long pricingRuleId,
                     @Param("inputCreditsPerK") Long inputCreditsPerK,
                     @Param("outputCreditsPerK") Long outputCreditsPerK,
                     @Param("reasoningCreditsPerK") Long reasoningCreditsPerK,
                     @Param("cachedCreditsPerK") Long cachedCreditsPerK,
                     @Param("source") String source,
                     @Param("sourceRequestId") String sourceRequestId,
                     @Param("now") LocalDateTime now);

    @Select("""
            SELECT id, reservation_no AS reservationNo, actual_credits AS actualCredits,
                   unbilled_credits AS unbilledCredits, request_hash AS requestHash
            FROM qt_usages WHERE idempotency_key = #{key}
            """)
    UsageRecord findUsageByKey(String key);

    @Select("""
            SELECT id, reservation_no AS reservationNo, actual_credits AS actualCredits,
                   unbilled_credits AS unbilledCredits, request_hash AS requestHash
            FROM qt_usages WHERE idempotency_key = #{key} FOR SHARE
            """)
    UsageRecord findUsageForShareByKey(String key);

    @Select("""
            SELECT id, reservation_no AS reservationNo, outcome,
                   prompt_tokens AS promptTokens, completion_tokens AS completionTokens,
                   reasoning_tokens AS reasoningTokens, cached_tokens AS cachedTokens,
                   cache_miss_tokens AS cacheMissTokens, llm_calls AS llmCalls,
                   tool_calls AS toolCalls, web_calls AS webCalls,
                   actual_credits AS actualCredits, unbilled_credits AS unbilledCredits,
                   written_off_credits AS writtenOffCredits,
                   source, source_request_id AS sourceRequestId
            FROM qt_usages WHERE idempotency_key = #{key} FOR SHARE
            """)
    UsageSnapshot findUsageSnapshotForShareByKey(String key);

    @Select("<script>SELECT " + COLUMNS + " FROM qt_reservations WHERE 1 = 1"
            + "<if test='userId != null'> AND user_id = #{userId}</if>"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "<if test='from != null'> AND created_at &gt;= #{from}</if>"
            + "<if test='to != null'> AND created_at &lt;= #{to}</if>"
            + " ORDER BY id DESC LIMIT #{limit} OFFSET #{offset}</script>")
    List<Reservation> searchReservations(@Param("userId") Long userId,
                                         @Param("status") String status,
                                         @Param("from") LocalDateTime from,
                                         @Param("to") LocalDateTime to,
                                         @Param("limit") int limit, @Param("offset") long offset);

    @Select("<script>SELECT COUNT(*) FROM qt_reservations WHERE 1 = 1"
            + "<if test='userId != null'> AND user_id = #{userId}</if>"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "<if test='from != null'> AND created_at &gt;= #{from}</if>"
            + "<if test='to != null'> AND created_at &lt;= #{to}</if>"
            + "</script>")
    long countReservations(@Param("userId") Long userId, @Param("status") String status,
                           @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    @Select("<script>SELECT COUNT(*) AS totalReservations,"
            + " COALESCE(SUM(reserved_credits), 0) AS totalReservedCredits,"
            + " COALESCE(SUM(actual_credits), 0) AS totalActualCredits,"
            + " COALESCE(SUM(unbilled_credits), 0) AS totalUnbilledCredits"
            + " FROM qt_reservations WHERE 1 = 1"
            + "<if test='userId != null'> AND user_id = #{userId}</if>"
            + "<if test='status != null'> AND status = #{status}</if>"
            + "<if test='from != null'> AND created_at &gt;= #{from}</if>"
            + "<if test='to != null'> AND created_at &lt;= #{to}</if>"
            + "</script>")
    com.bookfriend.foundation.quota.domain.UsageSummary summarizeReservations(
            @Param("userId") Long userId, @Param("status") String status,
            @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    @Select("""
            SELECT COALESCE(SUM(amount), 0) FROM (
                SELECT unbilled_credits AS amount FROM qt_reservations
                WHERE user_id = #{userId} AND unbilled_credits > 0
                UNION ALL
                SELECT unbilled_credits FROM qt_usages
                WHERE user_id = #{userId} AND reservation_no LIKE 'postpaid:%'
                  AND unbilled_credits > 0
            ) t
            """)
    long sumUnbilledByUser(@Param("userId") long userId);

    @Select("""
            SELECT COUNT(DISTINCT t.user_id) AS userCount,
                   COALESCE(SUM(t.unbilled_credits), 0) AS totalOutstandingCredits,
                   MIN(t.created_at) AS oldestCreatedAt
            FROM (
                SELECT user_id, unbilled_credits, created_at FROM qt_reservations
                WHERE unbilled_credits > 0
                UNION ALL
                SELECT user_id, unbilled_credits, created_at FROM qt_usages
                WHERE reservation_no LIKE 'postpaid:%' AND unbilled_credits > 0
            ) t
            """)
    com.bookfriend.foundation.quota.domain.UnbilledStats unbilledStats();

    @Select("""
            SELECT t.user_id AS userId,
                   SUM(t.unbilled_credits) AS outstandingCredits,
                   SUM(CASE WHEN t.kind = 'RESERVATION' THEN t.unbilled_credits ELSE 0 END)
                       AS reservationCredits,
                   SUM(CASE WHEN t.kind = 'POSTPAID' THEN t.unbilled_credits ELSE 0 END)
                       AS postpaidCredits,
                   COALESCE(SUM(t.written_off_credits), 0) AS writtenOffCredits,
                   SUM(CASE WHEN t.unbilled_credits > 0 THEN 1 ELSE 0 END) AS itemCount,
                   MIN(CASE WHEN t.unbilled_credits > 0 THEN t.created_at END) AS oldestCreatedAt,
                   COALESCE(MAX(cl.credit_limit_credits), #{defaultLimit}) AS creditLimitCredits
            FROM (
                SELECT user_id, unbilled_credits, written_off_credits, created_at,
                       'RESERVATION' AS kind
                FROM qt_reservations
                UNION ALL
                SELECT user_id, unbilled_credits, written_off_credits, created_at,
                       'POSTPAID' AS kind
                FROM qt_usages WHERE reservation_no LIKE 'postpaid:%'
            ) t
            LEFT JOIN qta_credit_limits cl ON cl.user_id = t.user_id
            GROUP BY t.user_id, cl.credit_limit_credits
            HAVING SUM(t.unbilled_credits) > 0
            ORDER BY outstandingCredits DESC, t.user_id
            LIMIT #{limit}
            """)
    List<com.bookfriend.foundation.quota.domain.UnbilledUserSummary> listUnbilledUsers(
            @Param("defaultLimit") long defaultLimit, @Param("limit") int limit);

    @Select("""
            SELECT t.kind, t.reservation_no AS reservationNo,
                   t.unbilled_credits AS unbilledCredits, t.created_at AS createdAt
            FROM (
                SELECT 'RESERVATION' AS kind, reservation_no, unbilled_credits, created_at
                FROM qt_reservations
                WHERE user_id = #{userId} AND unbilled_credits > 0
                UNION ALL
                SELECT 'POSTPAID' AS kind, reservation_no, unbilled_credits, created_at
                FROM qt_usages
                WHERE user_id = #{userId} AND reservation_no LIKE 'postpaid:%'
                  AND unbilled_credits > 0
            ) t
            ORDER BY t.created_at, t.reservation_no
            """)
    List<com.bookfriend.foundation.quota.domain.UnbilledItem> listUnbilledItems(
            @Param("userId") long userId);

    @Update("""
            UPDATE qt_reservations
            SET unbilled_credits = unbilled_credits - #{amount},
                written_off_credits = written_off_credits + #{amount},
                updated_at = #{now}
            WHERE reservation_no = #{no} AND unbilled_credits >= #{amount}
            """)
    int writeOffReservationUnbilled(@Param("no") String no, @Param("amount") long amount,
                                    @Param("now") LocalDateTime now);

    @Update("""
            UPDATE qt_usages
            SET unbilled_credits = unbilled_credits - #{amount},
                written_off_credits = written_off_credits + #{amount}
            WHERE reservation_no = #{no} AND unbilled_credits >= #{amount}
            """)
    int writeOffUsageUnbilled(@Param("no") String no, @Param("amount") long amount);
}
