package com.bookfriend.gateway.jobs;

import com.bookfriend.gateway.common.lock.JobLock;
import com.bookfriend.gateway.support.service.SupportSlaService;
import java.time.Duration;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Thin scheduler shell: scans breached support-ticket SLA clocks once a minute by default. */
@Component
@ConditionalOnProperty(
        prefix = "bf.gateway.jobs",
        name = "support-sla-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class SupportSlaJob {

    private static final Logger log = LoggerFactory.getLogger(SupportSlaJob.class);

    private final SupportSlaService slaService;
    private final JobLock jobLock;

    public SupportSlaJob(SupportSlaService slaService, JobLock jobLock) {
        this.slaService = slaService;
        this.jobLock = jobLock;
    }

    @Scheduled(fixedDelayString = "${bf.gateway.jobs.support-sla-interval-ms:60000}")
    public void run() {
        if (!jobLock.tryLock("support_sla", Duration.ofSeconds(120))) {
            return;
        }
        try {
            runLocked();
        } finally {
            jobLock.unlock("support_sla");
        }
    }

    private void runLocked() {
        try {
            SupportSlaService.ScanResult result = slaService.scan();
            int reminded = slaService.remindCloseSoon();
            int autoClosed = slaService.autoCloseResolved();
            if (result.firstResponse() > 0
                    || result.resolve() > 0
                    || result.released() > 0
                    || reminded > 0
                    || autoClosed > 0) {
                log.info(
                        "support sla job finished",
                        StructuredArguments.kv("event", "job_finished"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("job", "support_sla"),
                        StructuredArguments.kv("firstResponse", result.firstResponse()),
                        StructuredArguments.kv("resolve", result.resolve()),
                        StructuredArguments.kv("released", result.released()),
                        StructuredArguments.kv("reminded", reminded),
                        StructuredArguments.kv("autoClosed", autoClosed));
            }
        } catch (RuntimeException e) {
            log.error(
                    "support sla job failed",
                    StructuredArguments.kv("event", "job_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("job", "support_sla"),
                    e);
        }
    }
}
