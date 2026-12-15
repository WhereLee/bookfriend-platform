package com.bookfriend.foundation.quota.persistence;

import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.domain.UsageRecord;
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
                 reasoning_credits_per_k, cached_credits_per_k, created_at)
            VALUES
                (#{reservationNo}, #{userId}, #{outcome}, #{promptTokens}, #{completionTokens},
                 #{reasoningTokens}, #{cachedTokens}, #{cacheMissTokens}, #{llmCalls},
                 #{toolCalls}, #{webCalls}, #{jobType}, #{actualCredits}, #{unbilledCredits},
                 #{reportedAt}, #{idempotencyKey}, #{requestHash}, #{pricingRuleId},
                 #{inputCreditsPerK}, #{outputCreditsPerK}, #{reasoningCreditsPerK},
                 #{cachedCreditsPerK}, #{now})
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
}
