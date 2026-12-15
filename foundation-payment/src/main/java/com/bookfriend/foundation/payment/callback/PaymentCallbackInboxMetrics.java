package com.bookfriend.foundation.payment.callback;

import com.bookfriend.foundation.payment.persistence.PaymentCallbackMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class PaymentCallbackInboxMetrics {

    private static final Logger log = LoggerFactory.getLogger(PaymentCallbackInboxMetrics.class);

    private final PaymentCallbackMapper callbacks;
    private final Clock clock;
    private final Counter receivedCounter;
    private final Counter processedCounter;
    private final Counter retryCounter;
    private final Counter deadCounter;
    private final AtomicLong oldestAgeSeconds = new AtomicLong();
    private final AtomicLong pending = new AtomicLong();
    private final AtomicLong deadGauge = new AtomicLong();

    public PaymentCallbackInboxMetrics(MeterRegistry registry, PaymentCallbackMapper callbacks,
                                       Clock clock) {
        this.callbacks = callbacks;
        this.clock = clock;
        this.receivedCounter = registry.counter("payment_callback_inbox_received_total");
        this.processedCounter = registry.counter("payment_callback_inbox_processed_total");
        this.retryCounter = registry.counter("payment_callback_inbox_retry_total");
        this.deadCounter = registry.counter("payment_callback_inbox_dead_total");
        Gauge.builder("payment_callback_inbox_oldest_age_seconds", oldestAgeSeconds,
                        AtomicLong::doubleValue)
                .description("支付回调 Inbox 待处理记录中最老一条的年龄（秒，排除未验签历史行）")
                .register(registry);
        Gauge.builder("bookfriend_payment_callback_inbox_pending", pending,
                        AtomicLong::doubleValue)
                .description("支付回调 Inbox 待处理记录数（RECEIVED/RETRY/PROCESSING，仅 verified=true）")
                .register(registry);
        Gauge.builder("bookfriend_payment_callback_inbox_dead", deadGauge,
                        AtomicLong::doubleValue)
                .description("支付回调 Inbox DEAD 记录数（仅 verified=true）")
                .register(registry);
    }

    public void received() {
        receivedCounter.increment();
    }

    public void processed() {
        processedCounter.increment();
    }

    public void retry() {
        retryCounter.increment();
    }

    public void dead() {
        deadCounter.increment();
    }

    public void dead(long count) {
        if (count > 0) {
            deadCounter.increment(count);
        }
    }

    public void refreshGauges() {
        try {
            LocalDateTime now = LocalDateTime.now(clock);
            LocalDateTime oldest = callbacks.findOldestPendingReceivedAt();
            long ageSeconds = oldest == null ? 0L
                    : Math.max(0L, Duration.between(oldest, now).getSeconds());
            oldestAgeSeconds.set(ageSeconds);
            pending.set(callbacks.countPending());
            deadGauge.set(callbacks.countDead());
        } catch (RuntimeException error) {
            log.warn("payment callback inbox gauge refresh failed error={}",
                    error.getClass().getSimpleName());
        }
    }
}
