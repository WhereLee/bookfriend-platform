package com.bookfriend.gateway.support.assistant;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.config.SupportAssistantProperties;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * SUP-13: runtime protections around the ops ticket assistant — a per-operator minute rate limit,
 * an in-memory circuit breaker for the LLM provider (consecutive failures open the circuit so the
 * service degrades to the deterministic template instead of hammering a failing endpoint) and a
 * short-TTL cache of results keyed by (ticket, kind, revision).
 */
@Component
public class SupportAssistantGuard {

    private final SupportAssistantProperties properties;
    private final Clock clock;
    private final ConcurrentHashMap<Long, Window> windows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private volatile long circuitOpenUntilMs = 0L;

    public SupportAssistantGuard(SupportAssistantProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /** Fixed one-minute window per operator; exceeding it throws 429 with Retry-After. */
    public void checkRateLimit(long operatorId) {
        int limit = properties.getRateLimitPerMinute();
        if (limit <= 0) {
            return;
        }
        long minute = Math.floorDiv(clock.instant().getEpochSecond(), 60L);
        boolean[] exceeded = {false};
        windows.compute(operatorId, (id, current) -> {
            if (current == null || current.minute() != minute) {
                return new Window(minute, 1);
            }
            if (current.count() >= limit) {
                exceeded[0] = true;
                return current;
            }
            return new Window(minute, current.count() + 1);
        });
        if (windows.size() > 5000) {
            windows.clear();
        }
        if (exceeded[0]) {
            throw new ApiException(ErrorCode.RATE_LIMITED, "助手生成过于频繁，请稍后再试").withRetryAfter(60);
        }
    }

    public boolean llmAllowed() {
        return clock.instant().toEpochMilli() >= circuitOpenUntilMs;
    }

    public void recordLlmSuccess() {
        consecutiveFailures.set(0);
        circuitOpenUntilMs = 0L;
    }

    public void recordLlmFailure() {
        int threshold = properties.getCircuitFailureThreshold();
        if (threshold <= 0) {
            return;
        }
        if (consecutiveFailures.incrementAndGet() >= threshold) {
            circuitOpenUntilMs = clock.instant().toEpochMilli() + properties.getCircuitOpenSeconds() * 1000L;
            consecutiveFailures.set(0);
        }
    }

    public Cached getCached(String key) {
        Cached cached = cache.get(key);
        if (cached == null) {
            return null;
        }
        if (cached.expiresAtMs() <= clock.instant().toEpochMilli()) {
            cache.remove(key);
            return null;
        }
        return cached;
    }

    public void putCached(
            String key,
            String provider,
            String model,
            boolean degraded,
            String status,
            AssistantDraft draft,
            List<String> evidenceRefs) {
        if (properties.getCacheTtlSeconds() <= 0) {
            return;
        }
        if (cache.size() > 500) {
            cache.clear();
        }
        long expiresAt = clock.instant().toEpochMilli() + properties.getCacheTtlSeconds() * 1000L;
        cache.put(key, new Cached(provider, model, degraded, status, draft, evidenceRefs, expiresAt));
    }

    /** One generation result kept in the short-TTL cache. */
    public record Cached(
            String provider,
            String model,
            boolean degraded,
            String status,
            AssistantDraft draft,
            List<String> evidenceRefs,
            long expiresAtMs) {}

    private record Window(long minute, int count) {}
}
