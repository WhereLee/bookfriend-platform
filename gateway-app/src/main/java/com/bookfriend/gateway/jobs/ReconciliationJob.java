package com.bookfriend.gateway.jobs;

import com.bookfriend.gateway.common.lock.JobLock;
import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.payment.service.PaymentReconciliationService;
import com.bookfriend.gateway.reconciliation.service.ReconciliationService;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Thin scheduler shell: runs the previous business day's USAGE + LEDGER reconciliation
 * (idempotent; never rewrites money data, only appends OPEN diff items).
 */
@Component
@ConditionalOnProperty(
        prefix = "bf.gateway.jobs",
        name = "reconciliation-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class ReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);

    private final ReconciliationService reconciliationService;
    private final PaymentReconciliationService paymentReconciliationService;
    private final BusinessCalendar calendar;
    private final Clock clock;
    private final JobLock jobLock;

    public ReconciliationJob(
            ReconciliationService reconciliationService,
            PaymentReconciliationService paymentReconciliationService,
            BusinessCalendar calendar,
            Clock clock,
            JobLock jobLock) {
        this.reconciliationService = reconciliationService;
        this.paymentReconciliationService = paymentReconciliationService;
        this.calendar = calendar;
        this.clock = clock;
        this.jobLock = jobLock;
    }

    @Scheduled(fixedDelayString = "${bf.gateway.jobs.reconciliation-interval-ms:300000}")
    public void run() {
        if (!jobLock.tryLock("reconciliation", Duration.ofSeconds(600))) {
            return;
        }
        try {
            runLocked();
        } finally {
            jobLock.unlock("reconciliation");
        }
    }

    private void runLocked() {
        LocalDate bizDate = calendar.bizDate(clock.instant()).minusDays(1);
        try {
            List<ReconciliationService.RunResult> results = reconciliationService.runDailyFor(bizDate);
            int created = results.stream()
                    .mapToInt(ReconciliationService.RunResult::created)
                    .sum();
            // PAY-5: PAYMENT reconciliation runs on the same daily schedule; a channel outage is
            // logged and skipped instead of failing the already committed USAGE/LEDGER runs.
            int paymentCreated = 0;
            try {
                paymentCreated = paymentReconciliationService.run(bizDate);
            } catch (RuntimeException paymentError) {
                log.warn(
                        "payment reconciliation skipped for this run",
                        StructuredArguments.kv("event", "job_failed"),
                        StructuredArguments.kv("outcome", "degraded"),
                        StructuredArguments.kv("job", "payment-reconciliation"),
                        StructuredArguments.kv("bizDate", bizDate.toString()),
                        paymentError);
            }
            log.info(
                    "reconciliation job finished",
                    StructuredArguments.kv("event", "job_finished"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("job", "reconciliation"),
                    StructuredArguments.kv("bizDate", bizDate.toString()),
                    StructuredArguments.kv("diffItemsCreated", created + paymentCreated));
        } catch (RuntimeException e) {
            log.error(
                    "reconciliation job failed",
                    StructuredArguments.kv("event", "job_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("job", "reconciliation"),
                    StructuredArguments.kv("bizDate", bizDate.toString()),
                    e);
        }
    }
}
