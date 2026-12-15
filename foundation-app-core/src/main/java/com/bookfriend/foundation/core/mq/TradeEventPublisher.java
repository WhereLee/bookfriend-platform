package com.bookfriend.foundation.core.mq;

import com.bookfriend.foundation.common.outbox.OutboxEvent;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class TradeEventPublisher {

    private final KafkaTemplate<String, String> kafka;
    private final JsonMapper json;
    private final String topic;
    private final long sendTimeoutSeconds;

    public TradeEventPublisher(KafkaTemplate<String, String> kafka, JsonMapper json,
                               @Value("${bookfriend.mq.topic:bookfriend.events}") String topic,
                               @Value("${bookfriend.mq.send-timeout-seconds:5}") long sendTimeoutSeconds) {
        this.kafka = kafka;
        this.json = json;
        this.topic = topic;
        this.sendTimeoutSeconds = Math.max(1L, sendTimeoutSeconds);
    }

    public void publish(OutboxEvent event) {
        TradeEventEnvelope envelope = new TradeEventEnvelope(event.id(), event.aggregateType(),
                event.aggregateId(), event.eventType(), event.createdAt(), event.payloadJson());
        String value = json.writeValueAsString(envelope);
        String key = event.aggregateType() + ":" + event.aggregateId();
        try {
            kafka.send(topic, key, value).get(sendTimeoutSeconds, TimeUnit.SECONDS);
        } catch (Exception error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            Throwable cause = error.getCause() == null ? error : error.getCause();
            throw new IllegalStateException("Kafka 发布失败: " + cause.getClass().getSimpleName(), cause);
        }
    }

    String topic() {
        return topic;
    }
}
