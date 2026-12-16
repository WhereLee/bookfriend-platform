package com.bookfriend.foundation.gateway;

import com.bookfriend.foundation.common.resilience.RedisResilience;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.filter.OncePerRequestFilter;

public class GatewayRateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(GatewayRateLimitFilter.class);
    private static final Set<String> AUTH_ROUTES = Set.of(
            "/api/auth/register", "/api/auth/login", "/api/auth/refresh");

    private static final DefaultRedisScript<List> RATE_SCRIPT = new DefaultRedisScript<>(
            """
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
            local ttl = redis.call('PTTL', KEYS[1])
            if ttl == nil or ttl < 0 then ttl = tonumber(ARGV[1]) end
            if count > tonumber(ARGV[2]) then return {0, ttl} end
            return {1, ttl}
            """, List.class);

    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;
    private final RedisResilience resilience;
    private final int maxRequests;
    private final int authMaxRequests;
    private final long windowMillis;

    public GatewayRateLimitFilter(
            StringRedisTemplate redis,
            MeterRegistry metrics,
            RedisResilience resilience,
            @Value("${bookfriend.gateway.rate-limit.max-requests:120}") int maxRequests,
            @Value("${bookfriend.gateway.rate-limit.auth-max-requests:20}") int authMaxRequests,
            @Value("${bookfriend.gateway.rate-limit.window-seconds:60}") long windowSeconds) {
        this.redis = redis;
        this.metrics = metrics;
        this.resilience = resilience;
        this.maxRequests = Math.max(1, maxRequests);
        this.authMaxRequests = Math.max(1, authMaxRequests);
        this.windowMillis = Math.max(1L, windowSeconds) * 1000L;
    }

    public GatewayRateLimitFilter(StringRedisTemplate redis, MeterRegistry metrics,
                                  int maxRequests, int authMaxRequests, long windowSeconds) {
        this(redis, metrics, null, maxRequests, authMaxRequests, windowSeconds);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String path = GatewayProxyController.decodePath(request.getRequestURI());
        return path.equals("/actuator/health") || path.startsWith("/actuator/health/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = GatewayProxyController.decodePath(request.getRequestURI());
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        boolean authRoute = AUTH_ROUTES.contains(path);
        String scope;
        String identity;
        int limit;
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!authRoute && authentication != null && authentication.getPrincipal() instanceof Jwt jwt
                && jwt.getSubject() != null && !jwt.getSubject().isBlank()) {
            scope = "user";
            identity = jwt.getSubject();
            limit = maxRequests;
        } else {
            scope = authRoute ? "auth-ip" : "ip";
            identity = request.getRemoteAddr() == null ? "" : request.getRemoteAddr();
            limit = authRoute ? authMaxRequests : maxRequests;
        }
        String key = "gateway:rate:" + scope + ":" + sha256(identity);
        List<?> result;
        try {
            result = call(() -> redis.execute(RATE_SCRIPT, List.of(key),
                    Long.toString(windowMillis), Integer.toString(limit)));
        } catch (RuntimeException error) {
            metrics.counter("gateway_rate_limit_degraded_total", "scope", scope).increment();
            log.warn("gateway rate limit degraded scope={} error={}", scope, error.getClass().getSimpleName());
            filterChain.doFilter(request, response);
            return;
        }
        boolean allowed = result == null || result.isEmpty()
                || !(result.get(0) instanceof Number number) || number.longValue() != 0L;
        if (allowed) {
            filterChain.doFilter(request, response);
            return;
        }
        long ttlMillis = result.size() > 1 && result.get(1) instanceof Number number
                ? number.longValue() : windowMillis;
        long retryAfter = Math.max(1L, (ttlMillis + 999L) / 1000L);
        metrics.counter("gateway_rate_limited_total", "scope", scope).increment();
        String requestId = GatewaySecurityConfig.requestId(request);
        response.setStatus(429);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("X-Request-Id", requestId);
        response.setHeader("Retry-After", Long.toString(retryAfter));
        response.getWriter().write(GatewayErrors.body("RATE_LIMITED", "请求过于频繁",
                "scope=" + scope, requestId));
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private <T> T call(Supplier<T> action) {
        return resilience == null ? action.get() : resilience.execute("rate_limit", action);
    }
}
