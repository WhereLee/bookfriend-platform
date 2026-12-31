package com.bookfriend.gateway.gateway.upstream;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedBulkheadMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Per-channel resilience guards backed by Resilience4j registries and exported to Micrometer.
 *
 * <p>Circuit breakers protect against failing channels (failure-rate window, open cool-down,
 * half-open probe); semaphore bulkheads cap in-process concurrency per channel.
 */
@Component
public class ChannelGuard {

    private static final Logger log = LoggerFactory.getLogger(ChannelGuard.class);
    private static final String NAME_PREFIX = "channel-";

    private final CircuitBreakerRegistry circuitBreakers;
    private final BulkheadRegistry bulkheads;

    public ChannelGuard(UpstreamProperties properties, MeterRegistry meterRegistry) {
        CircuitBreakerConfig breakerConfig = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(properties.getCircuitBreakerSlidingWindowSize())
                .minimumNumberOfCalls(properties.getCircuitBreakerMinimumNumberOfCalls())
                .failureRateThreshold(properties.getCircuitBreakerFailureRateThreshold())
                .waitDurationInOpenState(Duration.ofMillis(properties.getCircuitBreakerWaitDurationMs()))
                .permittedNumberOfCallsInHalfOpenState(properties.getCircuitBreakerPermittedHalfOpenCalls())
                .build();
        this.circuitBreakers = CircuitBreakerRegistry.of(breakerConfig);
        this.bulkheads = BulkheadRegistry.of(BulkheadConfig.custom().build());
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(circuitBreakers).bindTo(meterRegistry);
        TaggedBulkheadMetrics.ofBulkheadRegistry(bulkheads).bindTo(meterRegistry);
        circuitBreakers
                .getEventPublisher()
                .onEntryAdded(entry -> entry.getAddedEntry().getEventPublisher().onStateTransition(event -> {
                    CircuitBreaker.State to = event.getStateTransition().getToState();
                    if (to == CircuitBreaker.State.OPEN) {
                        log.warn(
                                "upstream circuit opened",
                                StructuredArguments.kv("event", "upstream_circuit_opened"),
                                StructuredArguments.kv("outcome", "rejected"),
                                StructuredArguments.kv(
                                        "channelId", entry.getAddedEntry().getName()));
                    } else if (to == CircuitBreaker.State.CLOSED) {
                        log.info(
                                "upstream circuit closed",
                                StructuredArguments.kv("event", "upstream_circuit_closed"),
                                StructuredArguments.kv("outcome", "ok"),
                                StructuredArguments.kv(
                                        "channelId", entry.getAddedEntry().getName()));
                    }
                }));
    }

    public CircuitBreaker breaker(long channelId) {
        return circuitBreakers.circuitBreaker(NAME_PREFIX + channelId);
    }

    /** Current circuit-breaker state name for ops health display (CLOSED/OPEN/HALF_OPEN). */
    public String breakerState(long channelId) {
        return breaker(channelId).getState().name();
    }

    public Bulkhead bulkhead(long channelId, int maxConcurrency) {
        return bulkheads.bulkhead(
                NAME_PREFIX + channelId,
                BulkheadConfig.custom()
                        .maxConcurrentCalls(maxConcurrency)
                        .maxWaitDuration(Duration.ZERO)
                        .build());
    }

    public static void recordSuccess(CircuitBreaker breaker, long startedNanos) {
        breaker.onSuccess(System.nanoTime() - startedNanos, TimeUnit.NANOSECONDS);
    }

    public static void recordFailure(CircuitBreaker breaker, long startedNanos, Throwable error) {
        breaker.onError(System.nanoTime() - startedNanos, TimeUnit.NANOSECONDS, error);
    }
}
