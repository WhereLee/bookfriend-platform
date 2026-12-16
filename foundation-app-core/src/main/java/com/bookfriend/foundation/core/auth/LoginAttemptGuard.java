package com.bookfriend.foundation.core.auth;

import com.bookfriend.foundation.account.service.AccountExceptions;
import com.bookfriend.foundation.common.resilience.RedisResilience;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class LoginAttemptGuard {

    private static final Logger log = LoggerFactory.getLogger(LoginAttemptGuard.class);

    private static final DefaultRedisScript<List> CHECK_SCRIPT = new DefaultRedisScript<>(
            """
            local a = tonumber(redis.call('GET', KEYS[1]) or '0')
            local i = tonumber(redis.call('GET', KEYS[2]) or '0')
            local maxA = tonumber(ARGV[1])
            local maxI = tonumber(ARGV[2])
            if a >= maxA then
              local ttl = redis.call('PTTL', KEYS[1])
              if ttl == nil or ttl < 0 then ttl = 1000 end
              return {'A', ttl, a}
            end
            if i >= maxI then
              local ttl = redis.call('PTTL', KEYS[2])
              if ttl == nil or ttl < 0 then ttl = 1000 end
              return {'I', ttl, i}
            end
            return {'OK', 0, a}
            """, List.class);

    private static final DefaultRedisScript<List> RECORD_SCRIPT = new DefaultRedisScript<>(
            """
            local function bump(key, ttl)
              local count = redis.call('INCR', key)
              if count == 1 then redis.call('PEXPIRE', key, ttl) end
              return count
            end
            return {bump(KEYS[1], ARGV[1]), bump(KEYS[2], ARGV[1])}
            """, List.class);

    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;
    private final RedisResilience resilience;
    private final int maxAccountFailures;
    private final int maxIpFailures;
    private final long windowMillis;

    @Autowired
    public LoginAttemptGuard(
            StringRedisTemplate redis,
            MeterRegistry metrics,
            RedisResilience resilience,
            @Value("${bookfriend.auth.login-protection.max-account-failures:5}") int maxAccountFailures,
            @Value("${bookfriend.auth.login-protection.max-ip-failures:20}") int maxIpFailures,
            @Value("${bookfriend.auth.login-protection.window-seconds:900}") long windowSeconds) {
        this.redis = redis;
        this.metrics = metrics;
        this.resilience = resilience;
        this.maxAccountFailures = Math.max(1, maxAccountFailures);
        this.maxIpFailures = Math.max(1, maxIpFailures);
        this.windowMillis = Math.max(1L, windowSeconds) * 1000L;
    }

    public void assertAllowed(String username, String clientIp) {
        List<?> result;
        try {
            result = call("check", () -> redis.execute(CHECK_SCRIPT,
                    List.of(accountKey(username), ipKey(clientIp)),
                    Integer.toString(maxAccountFailures), Integer.toString(maxIpFailures)));
        } catch (RuntimeException error) {
            degraded("check", error);
            return;
        }
        if (result == null || result.isEmpty()) {
            return;
        }
        String scope = String.valueOf(result.get(0));
        if ("A".equals(scope) || "I".equals(scope)) {
            long ttlMillis = result.size() > 1 && result.get(1) instanceof Number number
                    ? number.longValue() : 1000L;
            long retryAfter = Math.max(1L, (ttlMillis + 999L) / 1000L);
            metrics.counter("auth_login_blocked_total", "scope", "A".equals(scope) ? "account" : "ip").increment();
            throw new AccountExceptions.LoginRateLimitedException(retryAfter);
        }
    }

    public void recordFailure(String username, String clientIp) {
        metrics.counter("auth_login_failures_total").increment();
        try {
            run("record", () -> redis.execute(RECORD_SCRIPT,
                    List.of(accountKey(username), ipKey(clientIp)), Long.toString(windowMillis)));
        } catch (RuntimeException error) {
            degraded("record", error);
        }
    }

    public void resetAccount(String username) {
        try {
            call("reset", () -> redis.delete(accountKey(username)));
        } catch (RuntimeException error) {
            degraded("reset", error);
        }
    }

    public int maxAccountFailures() {
        return maxAccountFailures;
    }

    public int maxIpFailures() {
        return maxIpFailures;
    }

    static String accountKey(String username) {
        String normalized = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        return "auth:login:fail:account:" + sha256(normalized);
    }

    static String ipKey(String clientIp) {
        String normalized = clientIp == null ? "" : clientIp.trim();
        return "auth:login:fail:ip:" + sha256(normalized);
    }

    private void degraded(String operation, RuntimeException error) {
        metrics.counter("auth_login_guard_degraded_total", "operation", operation).increment();
        log.warn("login protection degraded operation={} error={}", operation, error.getClass().getSimpleName());
    }

    private <T> T call(String operation, Supplier<T> action) {
        return resilience == null ? action.get() : resilience.execute("login_guard", action);
    }

    private void run(String operation, Runnable action) {
        if (resilience == null) {
            action.run();
        } else {
            resilience.run("login_guard", action);
        }
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }
}
