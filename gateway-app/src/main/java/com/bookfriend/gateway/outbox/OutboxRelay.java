package com.bookfriend.gateway.outbox;

import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.config.MqProperties;
import com.bookfriend.gateway.outbox.mapper.OutboxEventMapper;
import com.bookfriend.gateway.outbox.model.OutboxEventRow;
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
 * Outbox relay with a three-step protocol so no DB transaction ever waits on the MQ broker:
 *
 * <ol>
 *   <li>short tx: claim due rows with {@code FOR UPDATE SKIP LOCKED} and flip them to
 *       {@code SENDING} with a 60s lease (a crashed relay's lease expires and the row is reclaimed);
 *   <li>outside any tx: publish each claimed row synchronously to RocketMQ;
 *   <li>short tx per row: {@code PUBLISHED}, or back off ({@code PENDING}) / {@code FAILED}.
 * </ol>
 *
 * At-least-once delivery is unchanged (a crash between send and mark re-publishes, which consumers
 * absorb idempotently).
 */
@ConditionalOnProperty(prefix = "bf.gateway.mq", name = "enabled", havingValue = "true")
@Service
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final String EVENT_PAYMENT_SUCCEEDED = "PAYMENT_SUCCEEDED";
    private static final String EVENT_PAYMENT_REFUNDED = "PAYMENT_REFUNDED";
    private static final String EVENT_SETTLEMENT_RETRY = "SETTLEMENT_RETRY";
    private static final long CLAIM_LEASE_SECONDS = 60L;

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
        Instant now = clock.instant();
        List<OutboxEventRow> claimed = transactionTemplate.execute(status -> claimDue(now));
        if (claimed == null || claimed.isEmpty()) {
            return 0;
        }
        int published = 0;
        for (OutboxEventRow row : claimed) {
            try {
                String topic = topicFor(row.getEventType());
                publisher.publish(topic, row.getAggregateId(), row.getPayloadJson());
                transactionTemplate.executeWithoutResult(
                        status -> outboxEventMapper.markPublished(row.getId(), clock.instant()));
                published++;
                metrics.outboxPublished(row.getEventType());
                log.info(
                        "outbox event published",
                        StructuredArguments.kv("event", "outbox_published"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("eventType", row.getEventType()),
                        StructuredArguments.kv("aggregateId", row.getAggregateId()),
                        StructuredArguments.kv("topic", topic));
            } catch (RuntimeException e) {
                transactionTemplate.executeWithoutResult(status -> handleFailure(row, e, clock.instant()));
            }
        }
        return published;
    }

    private List<OutboxEventRow> claimDue(Instant now) {
        List<OutboxEventRow> due = outboxEventMapper.selectDueForUpdate(now, properties.getRelayBatchSize());
        Instant leaseUntil = now.plusSeconds(CLAIM_LEASE_SECONDS);
        for (OutboxEventRow row : due) {
            outboxEventMapper.markSending(row.getId(), leaseUntil);
        }
        return due;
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
