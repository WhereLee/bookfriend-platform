package com.bookfriend.foundation.core.mq;

import com.bookfriend.foundation.common.outbox.OutboxEvent;
import com.bookfriend.foundation.common.outbox.OutboxMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class OutboxRelayService {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayService.class);

    private final OutboxMapper outbox;
    private final TradeEventPublisher publisher;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final boolean enabled;
    private final int batchSize;
    private final int maxAttempts;

    public OutboxRelayService(OutboxMapper outbox, TradeEventPublisher publisher,
                              MeterRegistry metrics, Clock clock,
                              @Value("${bookfriend.mq.enabled:true}") boolean enabled,
                              @Value("${bookfriend.mq.relay-batch-size:100}") int batchSize,
                              @Value("${bookfriend.mq.relay-max-attempts:10}") int maxAttempts) {
        this.outbox = outbox;
        this.publisher = publisher;
        this.metrics = metrics;
        this.clock = clock;
        this.enabled = enabled;
        this.batchSize = Math.max(1, batchSize);
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    @Scheduled(fixedDelayString = "${bookfriend.mq.relay-poll-ms:1000}")
    public void poll() {
        try {
            runOnce();
        } catch (RuntimeException error) {
            log.warn("outbox relay poll failed", error);
        }
    }

    public int runOnce() {
        if (!enabled) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        List<OutboxEvent> due = outbox.findDue(now, batchSize);
        int published = 0;
        for (OutboxEvent event : due) {
            try {
                publisher.publish(event);
                outbox.markPublished(event.id(), now);
                metrics.counter("outbox_relay_total", "result", "published").increment();
                published++;
            } catch (RuntimeException error) {
                recordFailure(event, error, now);
                break;
            }
        }
        return published;
    }

    private void recordFailure(OutboxEvent event, RuntimeException error, LocalDateTime now) {
        String message = error.getMessage() == null
                ? error.getClass().getSimpleName() : error.getMessage();
        if (message.length() > 500) {
            message = message.substring(0, 500);
        }
        int nextAttempt = event.attempts() + 1;
        if (nextAttempt >= maxAttempts) {
            outbox.markDead(event.id(), message);
            metrics.counter("outbox_relay_total", "result", "dead").increment();
            log.error("outbox relay dead id={} type={} error={}", event.id(),
                    event.eventType(), message);
        } else {
            long delaySeconds = Math.min(300, 1L << Math.min(nextAttempt, 9));
            outbox.markRetry(event.id(), now.plusSeconds(delaySeconds), message);
            metrics.counter("outbox_relay_total", "result", "retry").increment();
            log.warn("outbox relay failed id={} type={} attempt={} error={}", event.id(),
                    event.eventType(), nextAttempt, message);
        }
    }
}
