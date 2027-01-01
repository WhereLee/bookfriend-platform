package com.bookfriend.gateway.jobs;

import com.bookfriend.gateway.outbox.OutboxRelay;
import java.time.Duration;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Schedules outbox → RocketMQ delivery (every 2s by default; only when MQ is enabled). */
@Component
@ConditionalOnProperty(prefix = "bf.gateway.mq", name = "enabled", havingValue = "true")
public class OutboxRelayJob {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayJob.class);

    private final OutboxRelay outboxRelay;
    private final boolean relayEnabled;
    private final JobLock jobLock;

    public OutboxRelayJob(
            OutboxRelay outboxRelay,
            @Value("${bf.gateway.jobs.outbox-relay-enabled:true}") boolean relayEnabled,
            JobLock jobLock) {
        this.outboxRelay = outboxRelay;
        this.relayEnabled = relayEnabled;
        this.jobLock = jobLock;
    }

    @Scheduled(fixedDelayString = "${bf.gateway.jobs.outbox-relay-interval-ms:2000}")
    public void run() {
        if (!relayEnabled) {
            return;
        }
        if (!jobLock.tryLock("outbox_relay", Duration.ofSeconds(30))) {
            return;
        }
        try {
            runLocked();
        } finally {
            jobLock.unlock("outbox_relay");
        }
    }

    private void runLocked() {
        try {
            int published = outboxRelay.relayDue();
            if (published > 0) {
                log.info(
                        "outbox relay job finished",
                        StructuredArguments.kv("event", "job_finished"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("job", "outbox_relay"),
                        StructuredArguments.kv("processed", published));
            }
        } catch (RuntimeException e) {
            log.error(
                    "outbox relay job failed",
                    StructuredArguments.kv("event", "job_failed"),
                    StructuredArguments.kv("outcome", "failed"),
                    StructuredArguments.kv("job", "outbox_relay"),
                    e);
        }
    }
}
