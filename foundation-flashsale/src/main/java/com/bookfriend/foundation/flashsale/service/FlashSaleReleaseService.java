package com.bookfriend.foundation.flashsale.service;

import com.bookfriend.foundation.common.outbox.OutboxEvent;
import com.bookfriend.foundation.common.outbox.OutboxMapper;
import com.bookfriend.foundation.flashsale.domain.Allocation;
import com.bookfriend.foundation.flashsale.persistence.ActivityMapper;
import com.bookfriend.foundation.flashsale.persistence.AllocationMapper;
import com.bookfriend.foundation.flashsale.persistence.UserQuotaMapper;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class FlashSaleReleaseService {

    private static final Logger log = LoggerFactory.getLogger(FlashSaleReleaseService.class);
    private static final int MAX_ATTEMPTS = 10;

    private final OutboxMapper outbox;
    private final AllocationMapper allocations;
    private final ActivityMapper activities;
    private final UserQuotaMapper userQuotas;
    private final TransactionTemplate transaction;
    private final FlashSaleStockCache stockCache;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final boolean mqEnabled;
    private final long fallbackAgeSeconds;

    @Autowired
    public FlashSaleReleaseService(OutboxMapper outbox, AllocationMapper allocations,
                                   ActivityMapper activities, UserQuotaMapper userQuotas,
                                   PlatformTransactionManager transactionManager,
                                   FlashSaleStockCache stockCache, Clock clock,
                                   MeterRegistry metrics,
                                   @Value("${bookfriend.mq.enabled:true}") boolean mqEnabled,
                                   @Value("${bookfriend.mq.fallback-age-seconds:60}") long fallbackAgeSeconds) {
        this.outbox = outbox;
        this.allocations = allocations;
        this.activities = activities;
        this.userQuotas = userQuotas;
        this.transaction = new TransactionTemplate(transactionManager);
        this.stockCache = stockCache;
        this.clock = clock;
        this.metrics = metrics;
        this.mqEnabled = mqEnabled;
        this.fallbackAgeSeconds = Math.max(0L, fallbackAgeSeconds);
    }

    public FlashSaleReleaseService(OutboxMapper outbox, AllocationMapper allocations,
                                   ActivityMapper activities, UserQuotaMapper userQuotas,
                                   PlatformTransactionManager transactionManager,
                                   FlashSaleStockCache stockCache, Clock clock) {
        this(outbox, allocations, activities, userQuotas, transactionManager, stockCache, clock,
                null, false, 60L);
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
            log.warn("flashsale release poll failed", error);
        }
    }

    public int runOnce() {
        LocalDateTime now = LocalDateTime.now(clock);
        List<OutboxEvent> due = outbox.findDueByType("order.closed", now, 100);
        return processBatch(due);
    }

    public int runFallbackOnce() {
        LocalDateTime now = LocalDateTime.now(clock);
        List<OutboxEvent> due = outbox.findDueByTypeBefore("order.closed",
                now.minusSeconds(fallbackAgeSeconds), now, 100);
        if (!due.isEmpty() && metrics != null) {
            metrics.counter("outbox_fallback_total", "event_type", "order.closed")
                    .increment(due.size());
        }
        return processBatch(due);
    }

    public void processEvent(OutboxEvent event) {
        transaction.executeWithoutResult(status -> apply(event));
    }

    private int processBatch(List<OutboxEvent> due) {
        int processed = 0;
        for (OutboxEvent event : due) {
            try {
                transaction.executeWithoutResult(status -> apply(event));
                processed++;
            } catch (RuntimeException error) {
                recordFailure(event, error);
            }
        }
        return processed;
    }

    private void apply(OutboxEvent event) {
        LocalDateTime now = LocalDateTime.now(clock);
        long orderId = event.aggregateId();
        Allocation allocation = allocations.findByOrderId(orderId);
        if (allocation != null
                && allocations.markReleased(orderId, releaseReason(event.payloadJson()), now) > 0) {
            activities.releaseSold(allocation.activityId(), now);
            userQuotas.releaseUsed(allocation.activityId(), allocation.userId(), now);
            invalidateAfterCommit(allocation.activityId(), allocation.userId());
        }
        outbox.markPublished(event.id(), now);
    }

    private static String releaseReason(String payloadJson) {
        if (payloadJson != null && payloadJson.contains("\"TIMEOUT\"")) {
            return "TIMEOUT";
        }
        if (payloadJson != null && payloadJson.contains("\"CANCELLED\"")) {
            return "CANCELLED";
        }
        return "UNKNOWN";
    }

    private void invalidateAfterCommit(long activityId, long userId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    stockCache.invalidate(activityId, userId);
                }
            });
        } else {
            stockCache.invalidate(activityId, userId);
        }
    }

    private void recordFailure(OutboxEvent event, RuntimeException error) {
        LocalDateTime now = LocalDateTime.now(clock);
        String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        if (message.length() > 500) {
            message = message.substring(0, 500);
        }
        if (event.attempts() + 1 >= MAX_ATTEMPTS) {
            outbox.markDead(event.id(), message);
            log.error("order.closed event dead id={}", event.id());
        } else {
            long delaySeconds = Math.min(300, 1L << Math.min(event.attempts() + 1, 9));
            outbox.markRetry(event.id(), now.plusSeconds(delaySeconds), message);
        }
    }
}
