package com.bookfriend.foundation.core.ops;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DataRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(DataRetentionJob.class);

    private final DataRetentionMapper retention;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final int outboxDays;
    private final int consumedDays;
    private final int auditDays;
    private final int reconDays;
    private final int batchSize;

    public DataRetentionJob(DataRetentionMapper retention, MeterRegistry metrics, Clock clock,
                            @Value("${bookfriend.retention.outbox-days:7}") int outboxDays,
                            @Value("${bookfriend.retention.consumed-days:14}") int consumedDays,
                            @Value("${bookfriend.retention.audit-days:90}") int auditDays,
                            @Value("${bookfriend.retention.recon-days:90}") int reconDays,
                            @Value("${bookfriend.retention.batch-size:500}") int batchSize) {
        this.retention = retention;
        this.metrics = metrics;
        this.clock = clock;
        this.outboxDays = Math.max(1, outboxDays);
        this.consumedDays = Math.max(1, consumedDays);
        this.auditDays = Math.max(1, auditDays);
        this.reconDays = Math.max(1, reconDays);
        this.batchSize = Math.max(1, batchSize);
    }

    @Scheduled(cron = "${bookfriend.retention.cron:0 30 3 * * *}")
    public void run() {
        try {
            runOnce();
        } catch (RuntimeException error) {
            log.warn("data retention job failed", error);
        }
    }

    public int runOnce() {
        LocalDateTime now = LocalDateTime.now(clock);
        int total = 0;
        total += deleteBatches("outbox", now.minusDays(outboxDays),
                retention::deletePublishedOutbox);
        total += deleteBatches("consumed_events", now.minusDays(consumedDays),
                retention::deleteConsumedEvents);
        total += deleteBatches("audit", now.minusDays(auditDays), retention::deleteAudit);
        total += deleteBatches("recon", now.minusDays(reconDays),
                retention::deleteReconReports);
        if (total > 0) {
            log.info("data retention removed {} rows", total);
        }
        return total;
    }

    private int deleteBatches(String table, LocalDateTime cutoff, Deleter deleter) {
        int total = 0;
        for (int batch = 0; batch < 20; batch++) {
            int deleted = deleter.delete(cutoff, batchSize);
            if (deleted <= 0) {
                break;
            }
            total += deleted;
            metrics.counter("retention_deleted_total", "table", table).increment(deleted);
            if (deleted < batchSize) {
                break;
            }
        }
        return total;
    }

    @FunctionalInterface
    private interface Deleter {
        int delete(LocalDateTime cutoff, int limit);
    }
}
