package com.bookfriend.gateway.jobs;

import com.bookfriend.gateway.common.time.BusinessCalendar;
import com.bookfriend.gateway.reconciliation.service.ReconciliationService;
import java.time.Clock;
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
    private final BusinessCalendar calendar;
    private final Clock clock;

    public ReconciliationJob(ReconciliationService reconciliationService, BusinessCalendar calendar, Clock clock) {
        this.reconciliationService = reconciliationService;
        this.calendar = calendar;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${bf.gateway.jobs.reconciliation-interval-ms:300000}")
    public void run() {
        LocalDate bizDate = calendar.bizDate(clock.instant()).minusDays(1);
        try {
            List<ReconciliationService.RunResult> results = reconciliationService.runDailyFor(bizDate);
            int created = results.stream()
                    .mapToInt(ReconciliationService.RunResult::created)
                    .sum();
            log.info(
                    "reconciliation job finished",
                    StructuredArguments.kv("event", "job_finished"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("job", "reconciliation"),
                    StructuredArguments.kv("bizDate", bizDate.toString()),
                    StructuredArguments.kv("diffItemsCreated", created));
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
