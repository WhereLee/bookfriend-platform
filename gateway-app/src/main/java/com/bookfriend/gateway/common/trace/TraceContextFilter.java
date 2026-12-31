package com.bookfriend.gateway.common.trace;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Establishes the request trace id (32 hex) before the server observation filter runs.
 *
 * <p>Injects a sampled W3C {@code traceparent} for that trace id so Micrometer Tracing/Brave creates
 * its span under the same trace id, making {@code X-Trace-Id}, log MDC and span ids consistent.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceContextFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String traceId = TraceContext.normalizeOrCreate(request.getHeader(TraceContext.HEADER));
        String traceparent = TraceContext.traceparent(traceId, TraceContext.newSpanId());
        response.setHeader(TraceContext.HEADER, traceId);
        MDC.put(TraceContext.MDC_KEY, traceId);
        try {
            filterChain.doFilter(new TraceParentRequestWrapper(request, traceparent), response);
        } finally {
            MDC.remove(TraceContext.MDC_KEY);
            MDC.remove(TraceContext.SPAN_MDC_KEY);
        }
    }

    /** Wraps the request so the observation filter reads our synthetic {@code traceparent}. */
    static final class TraceParentRequestWrapper extends HttpServletRequestWrapper {

        private final String traceparent;

        TraceParentRequestWrapper(HttpServletRequest request, String traceparent) {
            super(request);
            this.traceparent = traceparent;
        }

        @Override
        public String getHeader(String name) {
            if (TraceContext.TRACE_PARENT_HEADER.equalsIgnoreCase(name)) {
                return traceparent;
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if (TraceContext.TRACE_PARENT_HEADER.equalsIgnoreCase(name)) {
                return Collections.enumeration(List.of(traceparent));
            }
            return super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            Set<String> names = new LinkedHashSet<>();
            Enumeration<String> original = super.getHeaderNames();
            while (original != null && original.hasMoreElements()) {
                String name = original.nextElement();
                if (!TraceContext.TRACE_PARENT_HEADER.equalsIgnoreCase(name)) {
                    names.add(name);
                }
            }
            names.add(TraceContext.TRACE_PARENT_HEADER);
            return Collections.enumeration(names);
        }

        Map<String, String> traceHeaders() {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put(TraceContext.TRACE_PARENT_HEADER, traceparent);
            return headers;
        }
    }
}
