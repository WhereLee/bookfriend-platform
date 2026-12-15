package com.bookfriend.foundation.common.outbox;

import java.time.LocalDateTime;

public record OutboxEvent(
        long id,
        String aggregateType,
        long aggregateId,
        String eventType,
        String payloadJson,
        String status,
        int attempts,
        LocalDateTime nextAttemptAt,
        LocalDateTime createdAt) {
}
