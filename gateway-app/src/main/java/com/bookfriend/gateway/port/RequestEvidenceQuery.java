package com.bookfriend.gateway.port;

import java.time.Instant;

/** Read-only metered-request snapshot scoped to one user (gateway implements). */
public interface RequestEvidenceQuery {

    /** Returns the request only when it exists and belongs to {@code userId}; otherwise {@code null}. */
    RequestSnapshot findRequest(long userId, String requestId);

    record RequestSnapshot(
            String requestId,
            String model,
            String status,
            String settleStatus,
            Integer promptTokens,
            Integer completionTokens,
            Long costMicros,
            String usageSource,
            String errorCode,
            Instant createdAt) {}
}
