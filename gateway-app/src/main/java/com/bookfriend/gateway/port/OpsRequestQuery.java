package com.bookfriend.gateway.port;

import java.time.Instant;
import java.util.List;

/**
 * Read-only ops lookup of metered requests across all users (gateway implements). No prompt or
 * completion content exists in {@code chat_requests}; this port never widens that surface.
 */
public interface OpsRequestQuery {

    long countBetween(Instant from, Instant to);

    /** Requests between {@code from} (inclusive) and {@code to} (exclusive) that ended UPSTREAM_FAILED/TIMEOUT. */
    long countErrorsBetween(Instant from, Instant to);

    /** Keyset page (newest id first); all filters are optional and already validated by the caller. */
    Page page(Long userId, String status, String model, String requestId, Long beforeId, int limit);

    record RequestSummary(
            long id,
            String requestId,
            long userId,
            String model,
            boolean stream,
            String status,
            String settleStatus,
            Integer promptTokens,
            Integer completionTokens,
            Long costMicros,
            String usageSource,
            String errorCode,
            Instant createdAt,
            Instant finishedAt) {}

    record Page(List<RequestSummary> items, Long nextBeforeId) {}
}
