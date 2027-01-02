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

/** Schedules PAYMENT_REPAIR: prepay compensation, active query repair and refund query. */
@Component
@ConditionalOnProperty(
        prefix = "bf.gateway.jobs",
        name = "payment-repair-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class PaymentRepairJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentRepairJob.class);

    private final PaymentMaintenanceService maintenanceService;
    private final JobLock jobLock;

    public PaymentRepairJob(PaymentMaintenanceService maintenanceService, JobLock jobLock) {
        this.maintenanceService = maintenanceService;
        this.jobLock = jobLock;
    }

    @Scheduled(fixedDelayString = "${bf.gateway.jobs.payment-repair-interval-ms:30000}")
    public void run() {
        if (!jobLock.tryLock("payment_repair", Duration.ofSeconds(120))) {
            return;
        }
        try {
            runLocked();
        } finally {
            jobLock.unlock("payment_repair");
        }
    }

    private void runLocked() {
        try {
            int processed = maintenanceService.runRepair();
            if (processed > 0) {
                log.info(
                        "payment repair job finished",
                        StructuredArguments.kv("event", "job_finished"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("job", "payment_repair"),
                        StructuredArguments.kv("processed", processed));
            }
        } catch (RuntimeException e) {
            log.error(
                    "payment repair job failed",
                    StructuredArguments.kv("event", "job_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("job", "payment_repair"),
                    e);
        }
    }
}
