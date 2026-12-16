package com.bookfriend.foundation.core.idempotency;

import com.bookfriend.foundation.common.idempotency.LegacyHashPolicy;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class LegacyIdempotencyMonitor {

    private static final Logger log = LoggerFactory.getLogger(LegacyIdempotencyMonitor.class);

    private static final List<String> RESOURCES = List.of(
            "orders", "payments", "refunds", "reservations", "usages");

    private static final String COUNTS_SQL = """
            SELECT 'orders' AS resource, COUNT(*) AS remaining FROM ord_orders WHERE request_hash IS NULL
            UNION ALL
            SELECT 'payments', COUNT(*) FROM pay_payments WHERE request_hash IS NULL
            UNION ALL
            SELECT 'refunds', COUNT(*) FROM pay_refunds WHERE request_hash IS NULL
            UNION ALL
            SELECT 'reservations', COUNT(*) FROM qt_reservations WHERE request_hash IS NULL
            UNION ALL
            SELECT 'usages', COUNT(*) FROM qt_usages WHERE request_hash IS NULL
            """;

    private final JdbcTemplate jdbc;
    private final LegacyHashPolicy policy;
    private final Clock clock;
    private final Map<String, AtomicLong> remaining = new LinkedHashMap<>();
    private final AtomicLong total = new AtomicLong();
    private final AtomicLong cutoffEpochSeconds = new AtomicLong(-1);
    private volatile String lastLogged = "";

    public LegacyIdempotencyMonitor(JdbcTemplate jdbc, MeterRegistry metrics,
                                    LegacyHashPolicy policy, Clock clock) {
        this.jdbc = jdbc;
        this.policy = policy;
        this.clock = clock;
        for (String resource : RESOURCES) {
            AtomicLong count = new AtomicLong();
            remaining.put(resource, count);
            Gauge.builder("legacy_null_hash_remaining", count, AtomicLong::get)
                    .description("Legacy rows with request_hash NULL")
                    .tag("resource", resource)
                    .register(metrics);
        }
        Gauge.builder("legacy_null_hash_remaining", total, AtomicLong::get)
                .description("Legacy rows with request_hash NULL")
                .tag("resource", "total")
                .register(metrics);
        Gauge.builder("legacy_null_hash_cutoff_epoch_seconds", cutoffEpochSeconds,
                        AtomicLong::get)
                .description("Legacy null-hash grace cutoff as epoch seconds; -1 when disabled")
                .register(metrics);
        Gauge.builder("legacy_null_hash_cutoff_configured", policy,
                        value -> value.configured() ? 1.0 : 0.0)
                .description("Whether the legacy null-hash grace cutoff is configured")
                .register(metrics);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        refresh();
    }

    @Scheduled(initialDelayString = "${bookfriend.idempotency.monitor-initial-delay-ms:60000}",
            fixedDelayString = "${bookfriend.idempotency.monitor-interval-ms:300000}")
    public void refresh() {
        try {
            Map<String, Long> counts = new LinkedHashMap<>();
            jdbc.query(COUNTS_SQL, result -> {
                counts.put(result.getString("resource"), result.getLong("remaining"));
            });
            long sum = 0;
            for (String resource : RESOURCES) {
                long count = counts.getOrDefault(resource, 0L);
                remaining.get(resource).set(count);
                sum += count;
            }
            total.set(sum);
            LocalDateTime cutoff = policy.cutoff();
            cutoffEpochSeconds.set(cutoff == null ? -1
                    : cutoff.atZone(zone()).toEpochSecond());
            String snapshot = "total=" + sum + " orders=" + remaining.get("orders").get()
                    + " payments=" + remaining.get("payments").get()
                    + " refunds=" + remaining.get("refunds").get()
                    + " reservations=" + remaining.get("reservations").get()
                    + " usages=" + remaining.get("usages").get()
                    + " cutoff=" + (cutoff == null ? "none" : cutoff);
            if (!snapshot.equals(lastLogged)) {
                lastLogged = snapshot;
                log.info("legacy_null_hash_remaining {}", snapshot);
            }
        } catch (RuntimeException error) {
            log.warn("legacy_null_hash_remaining refresh failed: {}",
                    error.getClass().getSimpleName());
        }
    }

    public long total() {
        return total.get();
    }

    public long count(String resource) {
        AtomicLong count = remaining.get(resource);
        return count == null ? 0 : count.get();
    }

    public long cutoffEpochSeconds() {
        return cutoffEpochSeconds.get();
    }

    private ZoneId zone() {
        return clock.getZone();
    }
}
