package com.bookfriend.gateway.jobs;

import com.bookfriend.gateway.common.lock.JobLock;
import com.bookfriend.gateway.support.service.SupportAttachmentCleanupService;
import java.time.Duration;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** SUP-16: scheduled orphan-file sweep for the filesystem attachment backend. */
@Component
@ConditionalOnProperty(
        prefix = "bf.gateway.jobs",
        name = "attachment-cleanup-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class SupportAttachmentCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(SupportAttachmentCleanupJob.class);

    private final SupportAttachmentCleanupService cleanupService;
    private final JobLock jobLock;

    public SupportAttachmentCleanupJob(SupportAttachmentCleanupService cleanupService, JobLock jobLock) {
        this.cleanupService = cleanupService;
        this.jobLock = jobLock;
    }

    @Scheduled(fixedDelayString = "${bf.gateway.jobs.attachment-cleanup-interval-ms:3600000}")
    public void run() {
        if (!jobLock.tryLock("attachment_cleanup", Duration.ofSeconds(600))) {
            return;
        }
        try {
            int removed = cleanupService.cleanupOrphans();
            if (removed > 0) {
                log.info(
                        "attachment orphan cleanup finished",
                        StructuredArguments.kv("event", "job_finished"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("job", "attachment_cleanup"),
                        StructuredArguments.kv("removed", removed));
            }
        } catch (RuntimeException e) {
            log.error(
                    "attachment orphan cleanup failed",
                    StructuredArguments.kv("event", "job_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("job", "attachment_cleanup"),
                    e);
        } finally {
            jobLock.unlock("attachment_cleanup");
        }
    }
}
