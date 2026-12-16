package com.bookfriend.foundation.payment.service;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.outbox.OutboxEvent;
import com.bookfriend.foundation.common.outbox.OutboxMapper;
import com.bookfriend.foundation.common.quota.QuotaSettlementGuard;
import com.bookfriend.foundation.common.tx.DeadlockRetryTemplate;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderItem;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.wallet.service.WalletService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

@Service
public class FulfillmentService {

    private static final Logger log = LoggerFactory.getLogger(FulfillmentService.class);
    private static final int MAX_ATTEMPTS = 10;

    private final OutboxMapper outbox;
    private final OrderService orders;
    private final WalletService wallet;
    private final DeadlockRetryTemplate retry;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final AuditService audit;
    private final PaymentMapper payments;
    private final boolean mqEnabled;
    private final long fallbackAgeSeconds;
    private final QuotaSettlementGuard quotaGuard;

    @Autowired
    public FulfillmentService(OutboxMapper outbox, OrderService orders, WalletService wallet,
                              PlatformTransactionManager transactionManager, MeterRegistry metrics,
                              Clock clock, AuditService audit, PaymentMapper payments,
                              @Value("${bookfriend.mq.enabled:true}") boolean mqEnabled,
                              @Value("${bookfriend.mq.fallback-age-seconds:60}") long fallbackAgeSeconds,
                              QuotaSettlementGuard quotaGuard) {
        this.outbox = outbox;
        this.orders = orders;
        this.wallet = wallet;
        this.retry = new DeadlockRetryTemplate(transactionManager, 3,
                (operation, error) -> metrics.counter("trade_deadlock_retry_total",
                        "operation", operation).increment());
        this.metrics = metrics;
        this.clock = clock;
        this.audit = audit;
        this.payments = payments;
        this.mqEnabled = mqEnabled;
        this.fallbackAgeSeconds = Math.max(0L, fallbackAgeSeconds);
        this.quotaGuard = quotaGuard;
    }

    public FulfillmentService(OutboxMapper outbox, OrderService orders, WalletService wallet,
                              PlatformTransactionManager transactionManager, MeterRegistry metrics,
                              Clock clock, AuditService audit, PaymentMapper payments) {
        this(outbox, orders, wallet, transactionManager, metrics, clock, audit, payments,
                false, 60L, null);
    }

    @Scheduled(fixedDelayString = "${bookfriend.outbox.poll-ms:2000}")
    public void poll() {
        try {
            if (mqEnabled) {
                runFallbackOnce();
            } else {
                runOnce();
            }
        } catch (RuntimeException error) {
            log.warn("outbox poll failed", error);
        }
    }

    public int runOnce() {
        LocalDateTime now = LocalDateTime.now(clock);
        List<OutboxEvent> due = outbox.findDueByType("order.paid", now, 100);
        return processBatch(due);
    }

    public int runFallbackOnce() {
        LocalDateTime now = LocalDateTime.now(clock);
        List<OutboxEvent> due = outbox.findDueByTypeBefore("order.paid",
                now.minusSeconds(fallbackAgeSeconds), 100);
        if (!due.isEmpty()) {
            metrics.counter("outbox_fallback_total", "event_type", "order.paid")
                    .increment(due.size());
        }
        return processBatch(due);
    }

    public void processEvent(OutboxEvent event) {
        retry.executeWithoutResult("fulfillment", () -> apply(event));
    }

    private int processBatch(List<OutboxEvent> due) {
        int processed = 0;
        for (OutboxEvent event : due) {
            try {
                retry.executeWithoutResult("fulfillment", () -> apply(event));
                processed++;
            } catch (RuntimeException error) {
                recordFailure(event, error);
            }
        }
        return processed;
    }

    private void apply(OutboxEvent event) {
        LocalDateTime now = LocalDateTime.now(clock);
        Order snapshot = orders.get(event.aggregateId());
        if (snapshot == null) {
            skip(event, "MISSING");
            outbox.markPublished(event.id(), now);
            return;
        }
        if (snapshot.status() != OrderStatus.PAID) {
            skip(event, snapshot.status().name());
            outbox.markPublished(event.id(), now);
            return;
        }
        Order order = orders.lockById(snapshot.id());
        if (order == null || order.status() != OrderStatus.PAID) {
            skip(event, order == null ? "MISSING" : order.status().name());
            outbox.markPublished(event.id(), now);
            return;
        }
        Payment payment = payments.findSucceededByOrder(order.id());
        if (payment == null) {
            skip(event, "NO_PAYMENT");
            outbox.markPublished(event.id(), now);
            return;
        }
        Payment lockedPayment = payments.lockById(payment.id());
        if (lockedPayment == null) {
            skip(event, "NO_PAYMENT");
            outbox.markPublished(event.id(), now);
            return;
        }
        if (lockedPayment.refundedCents() > 0) {
            skip(event, "REFUND_STARTED");
        } else if (!orders.markFulfilled(order.id())) {
            skip(event, "CLAIM_LOST");
        } else {
            OrderItem item = orders.item(order.id());
            long credits = item.tokenAmount() * order.quantity();
            wallet.ensureAccount(order.userId(), now);
            wallet.lockAccount(order.userId());
            boolean issued = wallet.issueOrderCredits(order.userId(), order.id(), credits, now);
            if (issued && quotaGuard != null) {
                quotaGuard.collectUnbilledBestEffort(order.userId());
            }
            metrics.counter("order_fulfilled_total").increment();
        }
        outbox.markPublished(event.id(), now);
    }

    private void skip(OutboxEvent event, String reason) {
        metrics.counter("fulfillment_skipped_total").increment();
        log.warn("fulfillment skipped: orderId={} reason={}", event.aggregateId(), reason);

        audit.append("SYSTEM", 0, "FULFILLMENT_SKIPPED", "order", event.aggregateId(),
                "{\"reason\":\"" + reason + "\"}");
    }

    private void recordFailure(OutboxEvent event, RuntimeException error) {
        LocalDateTime now = LocalDateTime.now(clock);
        String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        if (message.length() > 500) {
            message = message.substring(0, 500);
        }
        if (event.attempts() + 1 >= MAX_ATTEMPTS) {
            outbox.markDead(event.id(), message);
            metrics.counter("outbox_dead_total").increment();
            log.error("outbox event dead id={} type={}", event.id(), event.eventType());
        } else {
            long delaySeconds = Math.min(300, 1L << Math.min(event.attempts() + 1, 9));
            outbox.markRetry(event.id(), now.plusSeconds(delaySeconds), message);
        }
    }
}
