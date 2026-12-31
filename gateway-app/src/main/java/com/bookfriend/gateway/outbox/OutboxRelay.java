package com.bookfriend.gateway.outbox;

import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.config.MqProperties;
import com.bookfriend.gateway.payment.mapper.OutboxEventMapper;
import com.bookfriend.gateway.payment.model.OutboxEventRow;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Outbox relay: claims due PENDING rows with {@code FOR UPDATE SKIP LOCKED}, publishes them to
 * RocketMQ synchronously and marks them PUBLISHED inside the same transaction (short lock hold;
 * a crash after send before commit re-delivers, which consumers absorb idempotently). Failures
 * back off exponentially up to {@code relay-max-attempts}, then become FAILED with an alert log.
 */
@ConditionalOnProperty(prefix = "bf.gateway.mq", name = "enabled", havingValue = "true")
@Service
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final String EVENT_PAYMENT_SUCCEEDED = "PAYMENT_SUCCEEDED";
    private static final String EVENT_PAYMENT_REFUNDED = "PAYMENT_REFUNDED";
    private static final String EVENT_SETTLEMENT_RETRY = "SETTLEMENT_RETRY";

    private final OutboxEventMapper outboxEventMapper;
    private final OutboxPublisher publisher;
    private final MqProperties properties;
    private final GatewayMetrics metrics;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public OutboxRelay(
            OutboxEventMapper outboxEventMapper,
            OutboxPublisher publisher,
            MqProperties properties,
            GatewayMetrics metrics,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.outboxEventMapper = outboxEventMapper;
        this.publisher = publisher;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    /** Publishes all due events once; returns the number of events successfully published. */
    public int relayDue() {
        Integer published = transactionTemplate.execute(status -> relayInTransaction());
        return published == null ? 0 : published;
    }

    private int relayInTransaction() {
        Instant now = clock.instant();
        List<OutboxEventRow> due = outboxEventMapper.selectDueForUpdate(now, properties.getRelayBatchSize());
        int published = 0;
        for (OutboxEventRow row : due) {
            try {
                publisher.publish(topicFor(row.getEventType()), row.getAggregateId(), row.getPayloadJson());
                outboxEventMapper.markPublished(row.getId(), clock.instant());
                published++;
                metrics.outboxPublished(row.getEventType());
                log.info(
                        "outbox event published",
                        StructuredArguments.kv("event", "outbox_published"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("eventType", row.getEventType()),
                        StructuredArguments.kv("aggregateId", row.getAggregateId()),
                        StructuredArguments.kv("topic", topicFor(row.getEventType())));
            } catch (RuntimeException e) {
                handleFailure(row, e, now);
            }
        }
        return published;
    }

    private void handleFailure(OutboxEventRow row, RuntimeException error, Instant now) {
        int attempts = row.getAttempts() + 1;
        String detail =
                error.getClass().getSimpleName() + (error.getMessage() == null ? "" : ": " + error.getMessage());
        if (detail.length() > 255) {
            detail = detail.substring(0, 255);
        }
        if (attempts >= properties.getRelayMaxAttempts()) {
            outboxEventMapper.markFailed(row.getId(), attempts, detail);
            metrics.outboxFailed(row.getEventType());
            log.error(
                    "outbox event failed permanently",
                    StructuredArguments.kv("event", "outbox_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("eventType", row.getEventType()),
                    StructuredArguments.kv("aggregateId", row.getAggregateId()),
                    StructuredArguments.kv("attempts", attempts),
                    StructuredArguments.kv("detail", detail));
            return;
        }
        long backoffSeconds = Math.min(60L, 1L << Math.min(attempts, 6));
        outboxEventMapper.markRetry(row.getId(), attempts, now.plusSeconds(backoffSeconds), detail);
        metrics.outboxRetry(row.getEventType());
        log.warn(
                "outbox event send failed; retry scheduled",
                StructuredArguments.kv("event", "outbox_retry"),
                StructuredArguments.kv("outcome", "degraded"),
                StructuredArguments.kv("eventType", row.getEventType()),
                StructuredArguments.kv("aggregateId", row.getAggregateId()),
                StructuredArguments.kv("attempts", attempts),
                StructuredArguments.kv("backoffSeconds", backoffSeconds),
                StructuredArguments.kv("detail", detail));
    }

    private String topicFor(String eventType) {
        if (EVENT_PAYMENT_SUCCEEDED.equals(eventType) || EVENT_PAYMENT_REFUNDED.equals(eventType)) {
            return properties.getPaymentTopic();
        }
        if (EVENT_SETTLEMENT_RETRY.equals(eventType)) {
            return properties.getSettlementRetryTopic();
        }
        throw new IllegalArgumentException("no topic mapped for outbox event type: " + eventType);
    }
}
