package com.bookfriend.foundation.core.ops;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class OpsMetricsPublisher {

    private static final Logger log = LoggerFactory.getLogger(OpsMetricsPublisher.class);

    private final OpsSummaryMapper summary;
    private final AtomicLong outboxNew = new AtomicLong();
    private final AtomicLong outboxDead = new AtomicLong();
    private final AtomicLong consumedEvents = new AtomicLong();
    private final AtomicLong reconOk = new AtomicLong();
    private final AtomicLong reconLastOkEpoch = new AtomicLong();
    private final AtomicLong reconMismatch24h = new AtomicLong();
    private final AtomicLong unreportedExpiredReservations = new AtomicLong();

    public OpsMetricsPublisher(OpsSummaryMapper summary, MeterRegistry metrics) {
        this.summary = summary;
        Gauge.builder("bookfriend_outbox_new", outboxNew, AtomicLong::get).register(metrics);
        Gauge.builder("bookfriend_outbox_dead", outboxDead, AtomicLong::get).register(metrics);
        Gauge.builder("bookfriend_consumed_events", consumedEvents, AtomicLong::get)
                .register(metrics);
        Gauge.builder("bookfriend_recon_ok", reconOk, AtomicLong::get).register(metrics);
        Gauge.builder("bookfriend_recon_last_ok_timestamp_seconds", reconLastOkEpoch,
                AtomicLong::get).register(metrics);
        Gauge.builder("bookfriend_recon_mismatch_24h", reconMismatch24h, AtomicLong::get)
                .register(metrics);
        Gauge.builder("bookfriend_quota_unreported_expired", unreportedExpiredReservations,
                AtomicLong::get).register(metrics);
    }

    @Scheduled(initialDelayString = "${bookfriend.ops.metrics-initial-delay-ms:15000}",
            fixedDelayString = "${bookfriend.ops.metrics-poll-ms:30000}")
    public void refresh() {
        try {
            outboxNew.set(summary.pendingOutbox());
            outboxDead.set(summary.deadOutbox());
            consumedEvents.set(summary.consumedEvents());
            String reconStatus = summary.latestReconStatus();
            reconOk.set("OK".equals(reconStatus) ? 1L : "MISMATCH".equals(reconStatus) ? 0L : -1L);
            reconLastOkEpoch.set(summary.latestReconOkEpochSeconds());
            reconMismatch24h.set(summary.recentReconMismatchCount());
            unreportedExpiredReservations.set(summary.unreportedExpiredReservations());
        } catch (RuntimeException error) {
            log.warn("ops metrics refresh failed error={}", error.getClass().getSimpleName());
        }
    }
}
