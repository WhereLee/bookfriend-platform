package com.bookfriend.gateway.payment.job;

import com.bookfriend.gateway.common.lock.JobLock;
import com.bookfriend.gateway.payment.service.PaymentMaintenanceService;
import java.time.Duration;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Schedules PAYMENT_CLOSE: closes expired PAYING orders at the channel (close-race safe). */
@Component
@ConditionalOnProperty(
        prefix = "bf.gateway.jobs",
        name = "payment-close-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class PaymentCloseJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentCloseJob.class);

    private final PaymentMaintenanceService maintenanceService;
    private final JobLock jobLock;

    public PaymentCloseJob(PaymentMaintenanceService maintenanceService, JobLock jobLock) {
        this.maintenanceService = maintenanceService;
        this.jobLock = jobLock;
    }

    @Scheduled(fixedDelayString = "${bf.gateway.jobs.payment-close-interval-ms:60000}")
    public void run() {
        if (!jobLock.tryLock("payment_close", Duration.ofSeconds(120))) {
            return;
        }
        try {
            runLocked();
        } finally {
            jobLock.unlock("payment_close");
        }
    }

    private void runLocked() {
        try {
            int processed = maintenanceService.runClose();
            if (processed > 0) {
                log.info(
                        "payment close job finished",
                        StructuredArguments.kv("event", "job_finished"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("job", "payment_close"),
                        StructuredArguments.kv("processed", processed));
            }
        } catch (RuntimeException e) {
            log.error(
                    "payment close job failed",
                    StructuredArguments.kv("event", "job_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("job", "payment_close"),
                    e);
        }
    }
}
