package com.bookfriend.foundation.core.mq;

import java.time.LocalDateTime;

public record TradeEventEnvelope(long eventId, String aggregateType, long aggregateId,
                                 String eventType, LocalDateTime occurredAt, String payload) {
}
