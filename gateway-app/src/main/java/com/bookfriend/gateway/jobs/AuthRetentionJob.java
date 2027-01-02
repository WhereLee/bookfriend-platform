package com.bookfriend.gateway.jobs;

import com.bookfriend.gateway.auth.service.AuthRetentionService;
import com.bookfriend.gateway.common.lock.JobLock;
import java.time.Duration;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Thin scheduler shell around {@link AuthRetentionService}; runs hourly by default. */
@Component
@ConditionalOnProperty(
        prefix = "bf.gateway.jobs",
        name = "auth-retention-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class AuthRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(AuthRetentionJob.class);

    private final AuthRetentionService retentionService;
    private final JobLock jobLock;

    public AuthRetentionJob(AuthRetentionService retentionService, JobLock jobLock) {
        this.retentionService = retentionService;
        this.jobLock = jobLock;
    }

    @Scheduled(fixedDelayString = "${bf.gateway.jobs.auth-retention-interval-ms:3600000}")
    public void run() {
        if (!jobLock.tryLock("auth_retention", Duration.ofSeconds(600))) {
            return;
        }
        try {
            runLocked();
        } finally {
            jobLock.unlock("auth_retention");
        }
    }

    private void runLocked() {
        try {
            AuthRetentionService.RetentionResult result = retentionService.purge();
            if (result.expiredDeviceCodes() > 0
                    || result.deletedDeviceCodes() > 0
                    || result.deletedRefreshTokens() > 0
                    || result.deletedResetCodes() > 0) {
                log.info(
                        "auth retention job finished",
                        StructuredArguments.kv("event", "job_finished"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("job", "auth_retention"),
                        StructuredArguments.kv("expiredDeviceCodes", result.expiredDeviceCodes()),
                        StructuredArguments.kv("deletedDeviceCodes", result.deletedDeviceCodes()),
                        StructuredArguments.kv("deletedRefreshTokens", result.deletedRefreshTokens()),
                        StructuredArguments.kv("deletedResetCodes", result.deletedResetCodes()));
            }
        } catch (RuntimeException e) {
            log.error(
                    "auth retention job failed",
                    StructuredArguments.kv("event", "job_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("job", "auth_retention"),
                    e);
        }
    }
}
