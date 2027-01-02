package com.bookfriend.gateway.jobs;

import com.bookfriend.gateway.common.lock.JobLock;
import com.bookfriend.gateway.support.service.SupportKbService;
import java.time.Duration;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** SUP-20: purges old kb_interactions analytics rows so the table stays bounded. */
@Component
@ConditionalOnProperty(
        prefix = "bf.gateway.jobs",
        name = "kb-retention-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class SupportKbRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(SupportKbRetentionJob.class);

    private final SupportKbService kbService;
    private final JobLock jobLock;

    public SupportKbRetentionJob(SupportKbService kbService, JobLock jobLock) {
        this.kbService = kbService;
        this.jobLock = jobLock;
    }

    @Scheduled(fixedDelayString = "${bf.gateway.jobs.kb-retention-interval-ms:86400000}")
    public void run() {
        if (!jobLock.tryLock("kb_retention", Duration.ofSeconds(600))) {
            return;
        }
        try {
            int removed = kbService.purgeInteractions();
            if (removed > 0) {
                log.info(
                        "kb interaction retention finished",
                        StructuredArguments.kv("event", "job_finished"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("job", "kb_retention"),
                        StructuredArguments.kv("removed", removed));
            }
        } catch (RuntimeException e) {
            log.error(
                    "kb interaction retention failed",
                    StructuredArguments.kv("event", "job_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("job", "kb_retention"),
                    e);
        } finally {
            jobLock.unlock("kb_retention");
        }
    }
}
