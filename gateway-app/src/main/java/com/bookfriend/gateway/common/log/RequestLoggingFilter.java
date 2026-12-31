package com.bookfriend.gateway.common.log;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Emits exactly one structured access log line per request (skipping actuator probes) with
 * duration, status and traceId. Query strings are never logged.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class RequestLoggingFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RequestLoggingFilter.class);

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/actuator/health")
                || path.startsWith("/actuator/prometheus")
                || path.equals("/actuator/info");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        long startedAt = System.nanoTime();
        try {
            filterChain.doFilter(request, response);
        } finally {
            long durationMs = (System.nanoTime() - startedAt) / 1_000_000L;
            int status = response.getStatus();
            Object event = StructuredArguments.kv("event", "http_request_completed");
            Object method = StructuredArguments.kv("method", request.getMethod());
            Object path = StructuredArguments.kv("path", request.getRequestURI());
            Object statusKv = StructuredArguments.kv("status", status);
            Object durationKv = StructuredArguments.kv("durationMs", durationMs);
            Object outcome =
                    StructuredArguments.kv("outcome", status >= 500 ? "failed" : status >= 400 ? "rejected" : "ok");
            if (status >= 500) {
                log.error("http_request_completed", event, method, path, statusKv, durationKv, outcome);
            } else if (status >= 400) {
                log.warn("http_request_completed", event, method, path, statusKv, durationKv, outcome);
            } else {
                log.info("http_request_completed", event, method, path, statusKv, durationKv, outcome);
            }
        }
    }
}
