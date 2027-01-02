package com.bookfriend.gateway.gateway.admission;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.redis.RedisKeys;
import com.bookfriend.gateway.common.redis.RedisScripts;
import com.bookfriend.gateway.config.AdmissionProperties;
import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.port.EntitlementQuery;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Redis-backed admission control: per-user RPM window, in-flight concurrency and TPM reservation
 * evaluated in one Lua round-trip; cross-instance channel concurrency counters; fail-closed with
 * 503 {@code DEPENDENCY_UNAVAILABLE} when Redis is unreachable.
 */
@Service
public class AdmissionGate {

    private static final Logger log = LoggerFactory.getLogger(AdmissionGate.class);
    private static final int WINDOW_TTL_SECONDS = 120;

    private final StringRedisTemplate redis;
    private final AdmissionProperties admissionProperties;
    private final EntitlementQuery entitlementQuery;
    private final GatewayProperties gatewayProperties;
    private final RedisScripts scripts;
    private final GatewayMetrics metrics;
    private final Clock clock;

    public AdmissionGate(
            StringRedisTemplate redis,
            AdmissionProperties admissionProperties,
            EntitlementQuery entitlementQuery,
            GatewayProperties gatewayProperties,
            RedisScripts scripts,
            GatewayMetrics metrics,
            Clock clock) {
        this.redis = redis;
        this.admissionProperties = admissionProperties;
        this.entitlementQuery = entitlementQuery;
        this.gatewayProperties = gatewayProperties;
        this.scripts = scripts;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** Atomically checks RPM, concurrency and TPM and reserves one slot plus {@code reservedTokens}. */
    public AdmissionLease acquire(long userId, long reservedTokens) {
        return acquire(userId, reservedTokens, entitlementQuery.activePlanLimits(userId));
    }

    /**
     * MONEY-7: same admission check with plan limits pre-resolved by the caller's entitlement
     * snapshot, so a chat request reads subscription and plan only once.
     */
    public AdmissionLease acquire(long userId, long reservedTokens, EntitlementQuery.PlanLimits plan) {
        long reserve = Math.max(0L, reservedTokens);
        Instant now = clock.instant();
        long epochSecond = now.getEpochSecond();
        long minute = Math.floorDiv(epochSecond, 60);
        int retryAfter = (int) Math.max(1L, 60L - Math.floorMod(epochSecond, 60L));
        String inflightKey = RedisKeys.inflightKey(userId);
        String tpmKey = RedisKeys.tpmKey(userId, minute);
        int rpmLimit = plan != null ? plan.rpmLimit() : admissionProperties.getRpmLimit();
        int concurrencyLimit = plan != null ? plan.maxConcurrency() : admissionProperties.getMaxConcurrency();
        int tpmLimit = plan != null ? plan.tpmLimit() : admissionProperties.getTpmLimit();
        String result;
        try {
            result = redis.execute(
                    scripts.admission(),
                    List.of(RedisKeys.rpmKey(userId, minute), inflightKey, tpmKey),
                    String.valueOf(rpmLimit),
                    String.valueOf(concurrencyLimit),
                    String.valueOf(tpmLimit),
                    String.valueOf(reserve),
                    String.valueOf(WINDOW_TTL_SECONDS),
                    String.valueOf(inflightTtlSeconds()),
                    String.valueOf(retryAfter));
        } catch (DataAccessException e) {
            throw dependencyUnavailable(e);
        }
        String[] parts = result == null ? new String[] {"ERROR", "1"} : result.split("\\|", 2);
        if ("OK".equals(parts[0])) {
            return new AdmissionLease(userId, inflightKey, tpmKey, reserve);
        }
        String reason = parts[0];
        int retry = parseRetryAfter(parts, retryAfter);
        String scope = reason.toLowerCase(Locale.ROOT);
        metrics.rateLimited(scope);
        String message = switch (reason) {
            case "RPM" -> "请求过于频繁，请稍后重试";
            case "CONCURRENCY" -> "并发请求过多，请稍后重试";
            case "TPM" -> "每分钟 token 配额已用尽，请稍后重试";
            default -> "请求被限流，请稍后重试";
        };
        log.warn(
                "admission rejected by rate limit",
                StructuredArguments.kv("event", "rate_limited"),
                StructuredArguments.kv("outcome", "rejected"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("scope", scope),
                StructuredArguments.kv("retryAfterSec", retry));
        throw new ApiException(ErrorCode.RATE_LIMITED, message)
                .withRetryAfter(retry)
                .withRateLimitScope(scope);
    }

    /**
     * Releases the in-flight slot and reconciles the TPM reservation: {@code actualTokens == null}
     * refunds the whole reservation (no chargeable usage). Redis failures are logged and rely on
     * key TTLs so a completed response is never turned into an error.
     */
    public void release(AdmissionLease lease, Integer actualTokens) {
        try {
            redis.execute(
                    scripts.release(),
                    List.of(lease.inflightKey(), lease.tpmKey()),
                    String.valueOf(lease.reservedTokens()),
                    String.valueOf(actualTokens == null ? -1 : actualTokens));
        } catch (DataAccessException e) {
            logDependencyDegraded("release", e);
        }
    }

    /** Tries to reserve one cross-instance channel slot; returns false when the channel is at capacity. */
    public boolean tryAcquireChannel(long channelId, int maxConcurrency) {
        String result;
        try {
            result = redis.execute(
                    scripts.channelAcquire(),
                    List.of(RedisKeys.channelKey(channelId)),
                    String.valueOf(maxConcurrency),
                    String.valueOf(inflightTtlSeconds()));
        } catch (DataAccessException e) {
            throw dependencyUnavailable(e);
        }
        if ("OK".equals(result)) {
            return true;
        }
        metrics.rateLimited("channel");
        return false;
    }

    public void releaseChannel(long channelId) {
        try {
            redis.execute(scripts.channelRelease(), List.of(RedisKeys.channelKey(channelId)));
        } catch (DataAccessException e) {
            logDependencyDegraded("channel_release", e);
        }
    }

    private int inflightTtlSeconds() {
        return gatewayProperties.getBilling().getHoldTtlSeconds() + 60;
    }

    private ApiException dependencyUnavailable(DataAccessException e) {
        logDependencyDegraded("admission", e);
        return new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    private void logDependencyDegraded(String operation, DataAccessException e) {
        log.warn(
                "redis unavailable during admission control",
                StructuredArguments.kv("event", "dependency_degraded"),
                StructuredArguments.kv("outcome", "degraded"),
                StructuredArguments.kv("dependency", "redis"),
                StructuredArguments.kv("operation", operation),
                StructuredArguments.kv("detail", e.getClass().getSimpleName()));
    }

    private static int parseRetryAfter(String[] parts, int fallback) {
        if (parts.length < 2) {
            return fallback;
        }
        try {
            return Math.max(1, Integer.parseInt(parts[1].trim()));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
