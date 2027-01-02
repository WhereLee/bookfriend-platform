package com.bookfriend.gateway.query.web;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.metrics.GatewayMetrics;
import com.bookfriend.gateway.common.redis.RedisKeys;
import com.bookfriend.gateway.common.redis.RedisScripts;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.config.GatewayProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * SUP-31: per-reader fixed-window limit on the wallet / usage / notification query + CSV routes
 * (Redis fixed window; degrade-open when Redis is unavailable because these are read-only APIs).
 */
@Configuration
public class ReaderQueryRateLimitConfig implements WebMvcConfigurer {

    private static final Logger log = LoggerFactory.getLogger(ReaderQueryRateLimitConfig.class);

    private final StringRedisTemplate redis;
    private final RedisScripts scripts;
    private final GatewayProperties properties;
    private final GatewayMetrics metrics;

    public ReaderQueryRateLimitConfig(
            StringRedisTemplate redis, RedisScripts scripts, GatewayProperties properties, GatewayMetrics metrics) {
        this.redis = redis;
        this.scripts = scripts;
        this.properties = properties;
        this.metrics = metrics;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
                    @Override
                    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                        enforce();
                        return true;
                    }
                })
                .addPathPatterns("/api/wallet/**", "/api/usage/**", "/api/notifications/**");
    }

    private void enforce() {
        int limit = properties.getReaderQuery().getRateLimitPerMinute();
        if (limit <= 0) {
            return;
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthPrincipal principal)) {
            return;
        }
        String key = RedisKeys.authWindowKey("reader-query", String.valueOf(principal.userId()));
        String result;
        try {
            result = redis.execute(scripts.authRateLimit(), List.of(key), String.valueOf(limit), "60");
        } catch (DataAccessException e) {
            log.warn(
                    "redis unavailable for reader query rate limit; allowing request",
                    StructuredArguments.kv("event", "dependency_degraded"),
                    StructuredArguments.kv("outcome", "degraded"),
                    StructuredArguments.kv("dependency", "redis"),
                    StructuredArguments.kv("detail", e.getClass().getSimpleName()));
            return;
        }
        if (result == null || result.startsWith("OK")) {
            return;
        }
        int retryAfter = 60;
        String[] parts = result.split("\\|", 2);
        if (parts.length == 2) {
            try {
                retryAfter = Math.max(1, Integer.parseInt(parts[1].trim()));
            } catch (NumberFormatException ignored) {
                // keep default
            }
        }
        metrics.rateLimited("reader_query");
        throw new ApiException(ErrorCode.RATE_LIMITED, "查询过于频繁，请稍后重试").withRetryAfter(retryAfter);
    }
}
