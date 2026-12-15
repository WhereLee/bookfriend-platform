package com.bookfriend.foundation.core.mq;

import com.bookfriend.foundation.common.outbox.OutboxEvent;
import com.bookfriend.foundation.flashsale.service.FlashSaleReleaseService;
import com.bookfriend.foundation.payment.service.FulfillmentService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Component
public class TradeEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(TradeEventConsumer.class);

    private final ConsumedEventMapper consumed;
    private final FulfillmentService fulfillment;
    private final FlashSaleReleaseService releases;
    private final JsonMapper json;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final String consumerGroup;

    public TradeEventConsumer(ConsumedEventMapper consumed, FulfillmentService fulfillment,
                              FlashSaleReleaseService releases, JsonMapper json,
                              MeterRegistry metrics, Clock clock,
                              @Value("${bookfriend.mq.consumer-group:bookfriend-core}")
                              String consumerGroup) {
        this.consumed = consumed;
        this.fulfillment = fulfillment;
        this.releases = releases;
        this.json = json;
        this.metrics = metrics;
        this.clock = clock;
        this.consumerGroup = consumerGroup;
    }

    @KafkaListener(topics = "${bookfriend.mq.topic:bookfriend.events}",
            groupId = "${bookfriend.mq.consumer-group:bookfriend-core}",
            autoStartup = "${bookfriend.mq.enabled:true}")
    @Transactional
    public void onMessage(ConsumerRecord<String, String> record) {
        TradeEventEnvelope envelope;
        try {
            envelope = json.readValue(record.value(), TradeEventEnvelope.class);
        } catch (RuntimeException error) {
            throw new IllegalArgumentException("MQ 事件负载不合法", error);
        }
        if (envelope == null || envelope.eventId() <= 0
                || envelope.eventType() == null || envelope.eventType().isBlank()) {
            throw new IllegalArgumentException("MQ 事件缺少必要字段");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        int inserted = consumed.insertIgnore(consumerGroup, envelope.eventId(),
                envelope.eventType(), now);
        if (inserted == 0) {
            metrics.counter("mq_events_consumed_total", "event_type", envelope.eventType(),
                    "result", "duplicate").increment();
            return;
        }
        OutboxEvent event = new OutboxEvent(envelope.eventId(), envelope.aggregateType(),
                envelope.aggregateId(), envelope.eventType(), envelope.payload(), "PUBLISHED", 0,
                null, envelope.occurredAt());
        switch (envelope.eventType()) {
            case "order.paid" -> fulfillment.processEvent(event);
            case "order.closed" -> releases.processEvent(event);
            case "payment.succeeded", "payment.failed", "refund.succeeded",
                 "flashsale.activity.started", "flashsale.activity.ended" -> {
                metrics.counter("mq_events_consumed_total", "event_type", envelope.eventType(),
                        "result", "noted").increment();
            }
            default -> {
                metrics.counter("mq_events_consumed_total", "event_type", envelope.eventType(),
                        "result", "ignored").increment();
                log.debug("ignored mq event type={} id={}", envelope.eventType(),
                        envelope.eventId());
            }
        }
        metrics.counter("mq_events_consumed_total", "event_type", envelope.eventType(),
                "result", "ok").increment();
    }
}
