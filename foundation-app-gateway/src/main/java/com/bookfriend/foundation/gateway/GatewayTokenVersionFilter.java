package com.bookfriend.foundation.gateway;

import com.bookfriend.foundation.common.resilience.RedisResilience;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;
import org.slf4j.MDC;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

public class GatewayTokenVersionFilter extends OncePerRequestFilter {

    private static final String KEY_PREFIX = "bf:auth:version:";

    private final CoreInternalClient core;
    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;
    private final RedisResilience resilience;
    private final boolean localProfile;

    public GatewayTokenVersionFilter(CoreInternalClient core, StringRedisTemplate redis,
                                     MeterRegistry metrics,
                                     org.springframework.core.env.Environment environment) {
        this(core, redis, metrics, environment, null);
    }

    public GatewayTokenVersionFilter(CoreInternalClient core, StringRedisTemplate redis,
                                     MeterRegistry metrics,
                                     org.springframework.core.env.Environment environment,
                                     RedisResilience resilience) {
        this.core = core;
        this.redis = redis;
        this.metrics = metrics;
        this.resilience = resilience;
        this.localProfile = environment.matchesProfiles("local");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.equals("/api/auth/login") || path.equals("/api/auth/register")
                || path.equals("/api/auth/refresh");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwt)) {
            filterChain.doFilter(request, response);
            return;
        }
        long userId;
        try {
            userId = Long.parseLong(jwt.getToken().getSubject());
        } catch (RuntimeException invalidSubject) {
            reject(response, request);
            return;
        }
        Number claim = jwt.getToken().getClaim("ver");
        int claimedVersion = claim == null ? 0 : claim.intValue();
        Integer version = null;
        String status = null;
        try {
            String raw = call(() -> redis.opsForValue().get(KEY_PREFIX + userId));
            if (raw != null && !raw.isBlank()) {
                String[] parts = raw.split("\\|", 2);
                if (parts.length == 2) {
                    version = Integer.parseInt(parts[0]);
                    status = parts[1];
                }
            }
        } catch (RuntimeException error) {
            metrics.counter("gateway_token_version_cache_degraded_total").increment();
        }
        if (version == null || status == null) {
            try {
                CoreInternalClient.TokenVersion loaded = core.tokenVersion(userId);
                version = loaded.version();
                status = loaded.status();
                if (!loaded.exists()) {
                    reject(response, request);
                    return;
                }
            } catch (CoreInternalClient.CoreUnavailableException unavailable) {
                metrics.counter("gateway_token_version_degraded_total").increment();
                if (localProfile) {
                    filterChain.doFilter(request, response);
                    return;
                }
                rejectUnavailable(response, request);
                return;
            }
        }
        if (!"ACTIVE".equals(status) || version != claimedVersion) {
            reject(response, request);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static void reject(HttpServletResponse response, HttpServletRequest request)
            throws IOException {
        String requestId = GatewaySecurityConfig.requestId(request);
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getOutputStream().write(GatewayErrors.body("UNAUTHORIZED", "令牌已失效",
                "token_version_revoked", requestId).getBytes(StandardCharsets.UTF_8));
    }

    private static void rejectUnavailable(HttpServletResponse response, HttpServletRequest request)
            throws IOException {
        String requestId = GatewaySecurityConfig.requestId(request);
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setContentType("application/json;charset=UTF-8");
        response.getOutputStream().write(GatewayErrors.body("UNAVAILABLE", "认证服务不可用",
                "token_version_unavailable", requestId).getBytes(StandardCharsets.UTF_8));
    }

    private <T> T call(Supplier<T> action) {
        return resilience == null ? action.get()
                : resilience.execute("token_version", action);
    }
}
