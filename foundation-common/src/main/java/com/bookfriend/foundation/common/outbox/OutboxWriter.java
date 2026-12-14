package com.bookfriend.foundation.common.outbox;

import java.time.LocalDateTime;
import org.springframework.stereotype.Service;

@Service
public class OutboxWriter {

    private final OutboxMapper outbox;

    public OutboxWriter(OutboxMapper outbox) {
        this.outbox = outbox;
    }

    public void append(String aggregateType, long aggregateId, String eventType,
                       String payloadJson, LocalDateTime now) {
        outbox.insert(aggregateType, aggregateId, eventType, payloadJson, now);
    }
}
