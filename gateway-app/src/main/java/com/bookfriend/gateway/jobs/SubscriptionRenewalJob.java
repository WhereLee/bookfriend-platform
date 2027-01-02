package com.bookfriend.gateway.jobs;

import com.bookfriend.gateway.billing.service.SubscriptionRenewalService;
import com.bookfriend.gateway.common.lock.JobLock;
import java.time.Duration;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Thin scheduler shell: renewal reminders + due renewals/grace/expiry every 5 minutes by default. */
@Component
@ConditionalOnProperty(
        prefix = "bf.gateway.jobs",
        name = "subscription-renewal-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class SubscriptionRenewalJob {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionRenewalJob.class);

    private final SubscriptionRenewalService renewalService;
    private final JobLock jobLock;

    public SubscriptionRenewalJob(SubscriptionRenewalService renewalService, JobLock jobLock) {
        this.renewalService = renewalService;
        this.jobLock = jobLock;
    }

    @Scheduled(fixedDelayString = "${bf.gateway.jobs.subscription-renewal-interval-ms:300000}")
    public void run() {
        if (!jobLock.tryLock("subscription_renewal", Duration.ofSeconds(600))) {
            return;
        }
        try {
            runLocked();
        } finally {
            jobLock.unlock("subscription_renewal");
        }
    }

    private void runLocked() {
        try {
            int reminders = renewalService.sendUpcomingReminders();
            int processed = renewalService.processDue();
            if (reminders > 0 || processed > 0) {
                log.info(
                        "subscription renewal job finished",
                        StructuredArguments.kv("event", "job_finished"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("job", "subscription_renewal"),
                        StructuredArguments.kv("reminders", reminders),
                        StructuredArguments.kv("processed", processed));
            }
        } catch (RuntimeException e) {
            log.error(
                    "subscription renewal job failed",
                    StructuredArguments.kv("event", "job_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("job", "subscription_renewal"),
                    e);
        }
    }
}
