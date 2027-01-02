package com.bookfriend.gateway.port;

import java.time.Instant;
import java.util.List;

/**
 * Read-only reader usage views over {@code chat_requests} (gateway implements): request pages,
 * one-request detail and the aggregate projections behind the usage summary. No prompt/completion
 * content exists in the table and none is exposed here.
 */
public interface ReaderUsageQuery {

    /** Keyset page (id descending): at most {@code limit} items plus the next cursor. */
    Page pageForUser(long userId, Long beforeId, int limit);

    /** Detail of one request owned by {@code userId}, or {@code null} when it does not exist. */
    RequestDetail detailForUser(long userId, String requestId);

    /** Most recent requests of one reader (newest first, capped at {@code limit}) for CSV export. */
    List<RequestDetail> recentForUser(long userId, int limit);

    List<ModelUsage> modelUsage(long userId, Instant from, Instant to);

    List<ClientUsage> clientUsage(long userId, Instant from, Instant to);

    List<DailyUsage> dailyUsage(long userId, Instant from, Instant to, int offsetMinutes);

    FailedStats failedStats(long userId, Instant from, Instant to);

    long sumCost(long userId, Instant from, Instant to);

    record RequestDetail(
            long id,
            String requestId,
            String model,
            boolean stream,
            String status,
            String settleStatus,
            Integer promptTokens,
            Integer completionTokens,
            Long costMicros,
            String usageSource,
            String errorCode,
            Integer ttftMs,
            Integer totalMs,
            Instant createdAt,
            Instant finishedAt,
            Long holdMicros,
            Long priceRuleId,
            Long inputUnitPrice,
            Long outputUnitPrice) {}

    record ModelUsage(
            String model,
            long requests,
            long failedRequests,
            long promptTokens,
            long completionTokens,
            long costMicros) {}

    record ClientUsage(String clientFeature, long requests, long failedRequests, long costMicros) {}

    record DailyUsage(String day, long requests, long costMicros) {}

    record FailedStats(long failedCount, long chargedCount, long releasedCount, long chargedMicros) {}

    record Page(List<RequestDetail> items, Long nextBeforeId) {}
}
