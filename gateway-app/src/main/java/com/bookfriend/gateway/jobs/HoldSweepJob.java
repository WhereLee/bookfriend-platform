package com.bookfriend.gateway.jobs;

import com.bookfriend.gateway.common.lock.JobLock;
import com.bookfriend.gateway.gateway.service.HoldSweeper;
import java.time.Duration;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Thin scheduler shell around {@link HoldSweeper}; runs every 30s by default. */
@Component
@ConditionalOnProperty(
        prefix = "bf.gateway.jobs",
        name = "hold-sweep-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class HoldSweepJob {

    private static final Logger log = LoggerFactory.getLogger(HoldSweepJob.class);

    private final HoldSweeper holdSweeper;
    private final JobLock jobLock;

    public HoldSweepJob(HoldSweeper holdSweeper, JobLock jobLock) {
        this.holdSweeper = holdSweeper;
        this.jobLock = jobLock;
    }

    @Scheduled(fixedDelayString = "${bf.gateway.jobs.hold-sweep-interval-ms:30000}")
    public void run() {
        if (!jobLock.tryLock("hold_sweep", Duration.ofSeconds(60))) {
            return;
        }
        try {
            runLocked();
        } finally {
            jobLock.unlock("hold_sweep");
        }
    }

    private void runLocked() {
        try {
            int processed = holdSweeper.sweepExpired();
            if (processed > 0) {
                log.info(
                        "hold sweep finished",
                        StructuredArguments.kv("event", "job_finished"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("job", "hold_sweep"),
                        StructuredArguments.kv("processed", processed));
            }
        } catch (RuntimeException e) {
            log.error(
                    "hold sweep failed",
                    StructuredArguments.kv("event", "job_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("job", "hold_sweep"),
                    e);
        }
    }
}
