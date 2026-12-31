package com.bookfriend.gateway.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.trace.TraceContext;
import org.junit.jupiter.api.Test;

class CommonContractTest {

    @Test
    void errorCatalogKeepsDocumentedStatusCodes() {
        assertThat(ErrorCode.INSUFFICIENT_BALANCE.httpStatus().value()).isEqualTo(402);
        assertThat(ErrorCode.RATE_LIMITED.httpStatus().value()).isEqualTo(429);
        assertThat(ErrorCode.RATE_LIMITED.retryable()).isTrue();
        assertThat(ErrorCode.TOKEN_INVALID.httpStatus().value()).isEqualTo(401);
        assertThat(ErrorCode.MODEL_NOT_ALLOWED.httpStatus().value()).isEqualTo(404);
        assertThat(ErrorCode.FORBIDDEN.httpStatus().value()).isEqualTo(403);
        assertThat(ErrorCode.DEPENDENCY_UNAVAILABLE.httpStatus().value()).isEqualTo(503);
    }

    @Test
    void traceIdAcceptsOnlySafeCallerProvidedValues() {
        assertThat(TraceContext.normalizeOrCreate("abcdef0123456789abcdef0123456789"))
                .isEqualTo("abcdef0123456789abcdef0123456789");
        assertThat(TraceContext.normalizeOrCreate("ABCDEF0123456789ABCDEF0123456789"))
                .isEqualTo("abcdef0123456789abcdef0123456789");
        assertThat(TraceContext.normalizeOrCreate("trace-it-0001abcd"))
                .hasSize(32)
                .matches("[0-9a-f]{32}");
        assertThat(TraceContext.normalizeOrCreate("bad value with spaces")).hasSize(32);
        assertThat(TraceContext.normalizeOrCreate(null)).hasSize(32);
        assertThat(TraceContext.normalizeOrCreate("x".repeat(65))).hasSize(32);
        assertThat(TraceContext.traceparent("abcdef0123456789abcdef0123456789", "0123456789abcdef"))
                .isEqualTo("00-abcdef0123456789abcdef0123456789-0123456789abcdef-01");
    }

    @Test
    void newTraceIdsAreDistinct32HexChars() {
        String first = TraceContext.newTraceId();
        String second = TraceContext.newTraceId();
        assertThat(first).hasSize(32).matches("[0-9a-f]{32}").isNotEqualTo(second);
    }
}
