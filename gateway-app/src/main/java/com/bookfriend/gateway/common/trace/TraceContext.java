package com.bookfriend.gateway.common.trace;

import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;

/**
 * Trace id helpers. The canonical trace id format is 32 lowercase hex chars (W3C Trace Context
 * compatible), so the same id can be injected into {@code traceparent} and adopted by Micrometer
 * Tracing/Brave: application logs, spans and the {@code X-Trace-Id} response header all agree.
 */
public final class TraceContext {

    public static final String HEADER = "X-Trace-Id";
    public static final String TRACE_PARENT_HEADER = "traceparent";
    public static final String MDC_KEY = "traceId";
    public static final String SPAN_MDC_KEY = "spanId";

    private static final Pattern VALID_TRACE_ID = Pattern.compile("[0-9a-fA-F]{32}");

    private TraceContext() {}

    /** Returns a new 32 lowercase hex trace id. */
    public static String newTraceId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /** Returns a random 16 lowercase hex span id for the synthetic W3C parent. */
    public static String newSpanId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    /** Accepts a caller-supplied 32-hex trace id (lowercased) or replaces invalid values. */
    public static String normalizeOrCreate(String candidate) {
        if (candidate != null) {
            String trimmed = candidate.trim();
            if (VALID_TRACE_ID.matcher(trimmed).matches()) {
                return trimmed.toLowerCase();
            }
        }
        return newTraceId();
    }

    /** Builds a sampled W3C traceparent header for the given trace id. */
    public static String traceparent(String traceId, String spanId) {
        return "00-" + traceId + "-" + spanId + "-01";
    }

    /** Current MDC trace id, or an empty string when absent. */
    public static String currentTraceId() {
        String value = MDC.get(MDC_KEY);
        return value == null ? "" : value;
    }
}
