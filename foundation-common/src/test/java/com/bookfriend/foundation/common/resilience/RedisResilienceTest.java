package com.bookfriend.foundation.common.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RedisResilienceTest {

    @Test
    void fastCallsKeepCircuitClosed() {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        RedisResilience resilience = new RedisResilience(metrics, new MutableClock(), 50, 4, 2,
                1000, 2);
        assertEquals("ok", resilience.execute("pricing", () -> "ok"));
        assertEquals(CircuitBreaker.State.CLOSED, resilience.state("pricing"));
        assertEquals(0.0, gauge(metrics, "pricing"));
        assertEquals(0.0, counter(metrics, "redis_resilience_degraded_total", "pricing", "slow"));
    }

    @Test
    void slowCallsOpenCircuitAndRejectFastUntilHalfOpenTrialSucceeds() {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock();
        RedisResilience resilience = new RedisResilience(metrics, clock, 20, 2, 2, 1000, 4);
        AtomicInteger calls = new AtomicInteger();
        for (int index = 0; index < 2; index++) {
            resilience.execute("pricing", () -> {
                calls.incrementAndGet();
                sleep(40);
                return "slow";
            });
        }
        assertEquals(CircuitBreaker.State.OPEN, resilience.state("pricing"));
        assertEquals(1.0, gauge(metrics, "pricing"));
        assertEquals(2.0, counter(metrics, "redis_resilience_degraded_total", "pricing", "slow"));

        RedisResilience.RedisDegradedException rejected = assertThrows(
                RedisResilience.RedisDegradedException.class,
                () -> resilience.execute("pricing", () -> {
                    calls.incrementAndGet();
                    return "unexpected";
                }));
        assertEquals("circuit_open", rejected.reason());
        assertEquals(2, calls.get());
        assertEquals(1.0, counter(metrics, "redis_resilience_rejected_total", "pricing",
                "circuit_open"));

        clock.advance(Duration.ofMillis(1000));
        assertEquals(CircuitBreaker.State.HALF_OPEN, resilience.state("pricing"));
        assertEquals(2.0, gauge(metrics, "pricing"));
        assertEquals("recovered", resilience.execute("pricing", () -> "recovered"));
        assertEquals(CircuitBreaker.State.CLOSED, resilience.state("pricing"));
        assertEquals(0.0, gauge(metrics, "pricing"));
    }

    @Test
    void halfOpenFailureReopensCircuit() {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock();
        RedisResilience resilience = new RedisResilience(metrics, clock, 20, 1, 1, 1000, 4);
        assertThrows(IllegalStateException.class, () -> resilience.execute("flashsale", () -> {
            throw new IllegalStateException("redis down");
        }));
        assertEquals(CircuitBreaker.State.OPEN, resilience.state("flashsale"));
        clock.advance(Duration.ofMillis(1000));
        assertThrows(IllegalStateException.class, () -> resilience.execute("flashsale", () -> {
            throw new IllegalStateException("still down");
        }));
        assertEquals(CircuitBreaker.State.OPEN, resilience.state("flashsale"));
        assertEquals(2.0, counter(metrics, "redis_resilience_degraded_total", "flashsale",
                "IllegalStateException"));
    }

    @Test
    void bulkheadRejectsWithoutOpeningCircuit() throws Exception {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        RedisResilience resilience = new RedisResilience(metrics, new MutableClock(), 5000, 4, 2,
                1000, 1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> first = pool.submit(() -> resilience.execute("rate_limit", () -> {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return "first";
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            RedisResilience.RedisDegradedException rejected = assertThrows(
                    RedisResilience.RedisDegradedException.class,
                    () -> resilience.execute("rate_limit", () -> "second"));
            assertEquals("bulkhead", rejected.reason());
            assertEquals(CircuitBreaker.State.CLOSED, resilience.state("rate_limit"));
            assertEquals(1.0, counter(metrics, "redis_resilience_rejected_total", "rate_limit",
                    "bulkhead"));
            release.countDown();
            assertEquals("first", first.get(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private static double counter(SimpleMeterRegistry metrics, String name, String component,
                                  String reason) {
        return metrics.find(name).counters().stream()
                .filter(item -> component.equals(item.getId().getTag("component")))
                .filter(item -> reason == null || reason.equals(item.getId().getTag("reason")))
                .mapToDouble(Counter::count).sum();
    }

    private static double gauge(SimpleMeterRegistry metrics, String component) {
        return metrics.find("redis_resilience_state").gauges().stream()
                .filter(item -> component.equals(item.getId().getTag("component")))
                .findFirst().orElseThrow().value();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class MutableClock extends Clock {

        private Instant current = Instant.parse("2026-12-16T12:00:00Z");

        void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
