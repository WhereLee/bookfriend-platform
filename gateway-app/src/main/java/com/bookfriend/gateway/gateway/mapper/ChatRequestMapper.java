package com.bookfriend.gateway.gateway.mapper;

import java.time.Instant;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * MyBatis mapper for {@code chat_requests} (no conversation content is ever stored). Money columns
 * mirror the hold/settle state machine; price snapshot columns are written once at admission.
 */
@Mapper
public interface ChatRequestMapper {

    int insert(
            @Param("requestId") String requestId,
            @Param("userId") long userId,
            @Param("tokenId") Long tokenId,
            @Param("clientFeature") String clientFeature,
            @Param("model") String model,
            @Param("stream") boolean stream,
            @Param("holdMicros") long holdMicros,
            @Param("priceRuleId") Long priceRuleId,
            @Param("inputUnitPrice") Long inputUnitPrice,
            @Param("outputUnitPrice") Long outputUnitPrice,
            @Param("estimatorVersion") String estimatorVersion,
            @Param("createdAt") Instant createdAt);

    int markStreaming(
            @Param("requestId") String requestId,
            @Param("upstreamChannelId") long upstreamChannelId,
            @Param("upstreamHttpStatus") int upstreamHttpStatus);

    int markSettled(
            @Param("requestId") String requestId,
            @Param("status") String status,
            @Param("errorCode") String errorCode,
            @Param("usageSource") String usageSource,
            @Param("promptTokens") Integer promptTokens,
            @Param("completionTokens") Integer completionTokens,
            @Param("costMicros") long costMicros,
            @Param("estimatorVersion") String estimatorVersion,
            @Param("ttftMs") Integer ttftMs,
            @Param("totalMs") int totalMs,
            @Param("upstreamHttpStatus") int upstreamHttpStatus,
            @Param("finishedAt") Instant finishedAt);

    int markReleased(
            @Param("requestId") String requestId,
            @Param("status") String status,
            @Param("errorCode") String errorCode,
            @Param("ttftMs") Integer ttftMs,
            @Param("totalMs") int totalMs,
            @Param("upstreamHttpStatus") Integer upstreamHttpStatus,
            @Param("finishedAt") Instant finishedAt);

    int markClosedWithUsage(
            @Param("requestId") String requestId,
            @Param("status") String status,
            @Param("errorCode") String errorCode,
            @Param("usageSource") String usageSource,
            @Param("promptTokens") Integer promptTokens,
            @Param("completionTokens") Integer completionTokens,
            @Param("estimatorVersion") String estimatorVersion,
            @Param("ttftMs") Integer ttftMs,
            @Param("totalMs") int totalMs,
            @Param("upstreamHttpStatus") Integer upstreamHttpStatus,
            @Param("finishedAt") Instant finishedAt);

    int markSettleFailed(@Param("requestId") String requestId, @Param("errorCode") String errorCode);

    int markHoldExpired(@Param("requestId") String requestId, @Param("now") Instant now);

    java.util.List<com.bookfriend.gateway.gateway.model.ChatRequestViewRow> selectByUser(
            @Param("userId") long userId, @Param("beforeId") Long beforeId, @Param("limit") int limit);

    com.bookfriend.gateway.gateway.model.ChatRequestViewRow selectDetailByRequestId(
            @Param("userId") long userId, @Param("requestId") String requestId);

    /** Ops overview: requests created in {@code [from, to)} across all readers. */
    long countBetween(@Param("from") Instant from, @Param("to") Instant to);

    /** Ops overview: requests in {@code [from, to)} that ended UPSTREAM_FAILED or TIMEOUT. */
    long countErrorsBetween(@Param("from") Instant from, @Param("to") Instant to);

    /** Ops request lookup across all readers (no content columns). */
    java.util.List<com.bookfriend.gateway.gateway.model.OpsRequestRow> selectForOps(
            @Param("userId") Long userId,
            @Param("status") String status,
            @Param("model") String model,
            @Param("requestId") String requestId,
            @Param("beforeId") Long beforeId,
            @Param("limit") int limit);

    /** Reader usage summary: per-model aggregate over the reader's requests in {@code [from, to)}. */
    java.util.List<com.bookfriend.gateway.gateway.model.ChatUsageModelRow> sumByModel(
            @Param("userId") long userId, @Param("from") Instant from, @Param("to") Instant to);

    /** Reader usage summary: per-client-feature aggregate in {@code [from, to)}. */
    java.util.List<com.bookfriend.gateway.gateway.model.ChatUsageClientRow> sumByClient(
            @Param("userId") long userId, @Param("from") Instant from, @Param("to") Instant to);

    /** Reader usage summary: per-business-day aggregate in {@code [from, to)}. */
    java.util.List<com.bookfriend.gateway.gateway.model.ChatUsageDailyRow> sumDaily(
            @Param("userId") long userId,
            @Param("from") Instant from,
            @Param("to") Instant to,
            @Param("offsetMinutes") int offsetMinutes);

    /** Reader usage summary: failed-request accounting in {@code [from, to)}. */
    com.bookfriend.gateway.gateway.model.ChatUsageFailedRow failedStats(
            @Param("userId") long userId, @Param("from") Instant from, @Param("to") Instant to);

    /** Reader usage summary: total cost micros in {@code [from, to)}. */
    long sumCost(@Param("userId") long userId, @Param("from") Instant from, @Param("to") Instant to);
}
