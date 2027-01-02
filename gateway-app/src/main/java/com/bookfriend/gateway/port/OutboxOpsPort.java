package com.bookfriend.gateway.port;

import java.time.Instant;
import java.util.List;

/**
 * PAY-NEW-3: ops-facing view and replay of outbox events. Admin services depend on this port
 * instead of the outbox mapper; replaying resets a FAILED event to PENDING with fresh attempts.
 */
public interface OutboxOpsPort {

    Page list(String status, Long beforeId, Integer limit);

    /** Returns {@code true} when a FAILED event was reset to PENDING. */
    boolean replay(long id);

    /** Number of events currently in the given status (e.g. PENDING / FAILED). */
    long countByStatus(String status);

    record OutboxEventView(
            long id,
            String eventType,
            String aggregateType,
            String aggregateId,
            String status,
            int attempts,
            String lastError,
            Instant nextAttemptAt,
            Instant createdAt,
            Instant publishedAt) {}

    record Page(List<OutboxEventView> items, Long nextBeforeId) {}
}
