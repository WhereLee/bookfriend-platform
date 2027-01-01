package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.auth.config.AuthProperties;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.redis.RedisKeys;
import com.bookfriend.gateway.common.redis.RedisScripts;
import java.util.List;
import java.util.Locale;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Fixed-window Redis limits in front of credential endpoints (login, register, device pairing,
 * refresh) to blunt brute-force and enumeration; fail-closed with 503 when Redis is unreachable.
 */
@Service
public class AuthRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(AuthRateLimiter.class);

    private final StringRedisTemplate redis;
    private final RedisScripts scripts;
    private final AuthProperties properties;
    private final GatewayMetrics metrics;

    public AuthRateLimiter(
            StringRedisTemplate redis, RedisScripts scripts, AuthProperties properties, GatewayMetrics metrics) {
        this.redis = redis;
        this.scripts = scripts;
        this.properties = properties;
        this.metrics = metrics;
    }

    public void checkLogin(String clientIp, String rawEmail) {
        String email = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
        String emailHash = Tokens.sha256Hex(email).substring(0, 16);
        enforce("login", clientIp + ":" + emailHash, properties.getRateLimit().getLoginPerMinute());
        // Email-only lockout dimension: rotating source IPs cannot bypass the per-account cap.
        enforce("login-email", emailHash, properties.getRateLimit().getLoginPerMinute() * 3);
    }

    public void checkPasswordForgot(String clientIp, String rawEmail) {
        String email = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
        String emailHash = Tokens.sha256Hex(email).substring(0, 16);
        enforce("forgot-ip", clientIp, properties.getRateLimit().getRegisterPerMinute());
        enforce("forgot-email", emailHash, properties.getRateLimit().getLoginPerMinute());
    }

    public void checkPasswordReset(String clientIp) {
        enforce("password-reset", clientIp, properties.getRateLimit().getLoginPerMinute());
    }

    public void checkDeviceApprove(String clientIp) {
        enforce("device-approve", clientIp, properties.getRateLimit().getDeviceStartPerMinute());
    }

    public void checkRegister(String clientIp) {
        enforce("register", clientIp, properties.getRateLimit().getRegisterPerMinute());
    }

    public void checkDeviceStart(String clientIp) {
        enforce("device-start", clientIp, properties.getRateLimit().getDeviceStartPerMinute());
    }

    public void checkDeviceToken(String clientIp) {
        enforce("device-token", clientIp, properties.getRateLimit().getDeviceTokenPerMinute());
    }

    public void checkTokenRefresh(String clientIp) {
        enforce("refresh", clientIp, properties.getRateLimit().getDeviceTokenPerMinute());
    }

    private void enforce(String scope, String discriminator, int limit) {
        String key = RedisKeys.authWindowKey(scope, discriminator);
        String result;
        try {
            result = redis.execute(
                    scripts.authRateLimit(),
                    List.of(key),
                    String.valueOf(limit),
                    String.valueOf(properties.getRateLimit().getWindowSeconds()));
        } catch (DataAccessException e) {
            log.warn(
                    "redis unavailable for credential rate limit",
                    StructuredArguments.kv("event", "dependency_degraded"),
                    StructuredArguments.kv("outcome", "degraded"),
                    StructuredArguments.kv("dependency", "redis"),
                    StructuredArguments.kv("detail", e.getClass().getSimpleName()));
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (result != null && result.startsWith("OK")) {
            return;
        }
        int retryAfter = properties.getRateLimit().getWindowSeconds();
        if (result != null) {
            String[] parts = result.split("\\|", 2);
            if (parts.length == 2) {
                try {
                    retryAfter = Math.max(1, Integer.parseInt(parts[1].trim()));
                } catch (NumberFormatException ignored) {
                    // keep window fallback
                }
            }
        }
        metrics.rateLimited("auth_" + scope);
        log.warn(
                "credential endpoint rate limited",
                StructuredArguments.kv("event", "rate_limited"),
                StructuredArguments.kv("outcome", "rejected"),
                StructuredArguments.kv("scope", "auth_" + scope),
                StructuredArguments.kv("retryAfterSec", retryAfter));
        throw new ApiException(ErrorCode.RATE_LIMITED, "操作过于频繁，请稍后重试").withRetryAfter(retryAfter);
    }
}
