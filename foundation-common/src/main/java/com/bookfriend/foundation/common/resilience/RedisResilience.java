package com.bookfriend.foundation.common.resilience;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class RedisResilience {

    private final MeterRegistry metrics;
    private final Clock clock;
    private final long slowThresholdMs;
    private final int windowSize;
    private final int failureThreshold;
    private final long openMillis;
    private final int maxConcurrent;
    private final ConcurrentHashMap<String, ComponentState> components = new ConcurrentHashMap<>();

    @Autowired
    public RedisResilience(MeterRegistry metrics,
                           @Value("${bookfriend.redis-resilience.slow-threshold-ms:300}")
                           long slowThresholdMs,
                           @Value("${bookfriend.redis-resilience.window-size:10}") int windowSize,
                           @Value("${bookfriend.redis-resilience.failure-threshold:5}")
                           int failureThreshold,
                           @Value("${bookfriend.redis-resilience.open-millis:10000}") long openMillis,
                           @Value("${bookfriend.redis-resilience.max-concurrent:32}") int maxConcurrent) {
        this(metrics, Clock.systemUTC(), slowThresholdMs, windowSize, failureThreshold, openMillis,
                maxConcurrent);
    }

    public RedisResilience(MeterRegistry metrics, Clock clock, long slowThresholdMs, int windowSize,
                           int failureThreshold, long openMillis, int maxConcurrent) {
        if (slowThresholdMs < 1 || windowSize < 1 || failureThreshold < 1
                || failureThreshold > windowSize || openMillis < 0 || maxConcurrent < 1) {
            throw new IllegalStateException("bookfriend.redis-resilience parameters invalid");
        }
        this.metrics = metrics;
        this.clock = clock;
        this.slowThresholdMs = slowThresholdMs;
        this.windowSize = windowSize;
        this.failureThreshold = failureThreshold;
        this.openMillis = openMillis;
        this.maxConcurrent = maxConcurrent;
    }

    public <T> T execute(String component, Supplier<T> call) {
        ComponentState state = stateOf(component);
        if (!state.semaphore.tryAcquire()) {
            metrics.counter("redis_resilience_rejected_total", "component", component,
                    "reason", "bulkhead").increment();
            throw new RedisDegradedException("bulkhead", "redis bulkhead saturated");
        }
        try {
            if (!state.breaker.tryAcquire()) {
                metrics.counter("redis_resilience_rejected_total", "component", component,
                        "reason", "circuit_open").increment();
                throw new RedisDegradedException("circuit_open", "redis circuit is open");
            }
            long start = System.nanoTime();
            try {
                T result = call.get();
                long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
                if (elapsedMs > slowThresholdMs) {
                    state.breaker.record(false);
                    metrics.counter("redis_resilience_degraded_total", "component", component,
                            "reason", "slow").increment();
                } else {
                    state.breaker.record(true);
                }
                return result;
            } catch (RuntimeException error) {
                state.breaker.record(false);
                metrics.counter("redis_resilience_degraded_total", "component", component,
                        "reason", error.getClass().getSimpleName()).increment();
                throw error;
            }
        } finally {
            state.semaphore.release();
        }
    }

    public void run(String component, Runnable action) {
        execute(component, () -> {
            action.run();
            return null;
        });
    }

    public CircuitBreaker.State state(String component) {
        return stateOf(component).breaker.state();
    }

    public void reset(String component) {
        stateOf(component).breaker.reset();
    }

    private ComponentState stateOf(String component) {
        return components.computeIfAbsent(component, name -> {
            ComponentState created = new ComponentState(
                    new CircuitBreaker(windowSize, failureThreshold, openMillis, clock),
                    new Semaphore(maxConcurrent));
            Gauge.builder("redis_resilience_state", created, value -> value.breaker.state().ordinal())
                    .tag("component", name).register(metrics);
            return created;
        });
    }

    private record ComponentState(CircuitBreaker breaker, Semaphore semaphore) {
    }

    public static class RedisDegradedException extends RuntimeException {

        private final String reason;

        public RedisDegradedException(String reason, String message) {
            super(message);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }
}
