package com.bookfriend.gateway.outbox;

import com.bookfriend.gateway.outbox.mapper.OutboxEventMapper;
import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * Transactional outbox write port. Domain services append events here inside their own business
 * transaction; the {@link OutboxRelay} publishes them asynchronously (at-least-once).
 */
@Component
public class OutboxAppender {

    private final OutboxEventMapper outboxEventMapper;

    public OutboxAppender(OutboxEventMapper outboxEventMapper) {
        this.outboxEventMapper = outboxEventMapper;
    }

    public void append(String eventType, String aggregateType, String aggregateId, String payloadJson, Instant now) {
        outboxEventMapper.insert(eventType, aggregateType, aggregateId, payloadJson, now, now);
    }
}
