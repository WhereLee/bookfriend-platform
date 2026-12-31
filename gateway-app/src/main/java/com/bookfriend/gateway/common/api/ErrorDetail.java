package com.bookfriend.gateway.common.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** Error envelope used by {@code /api/*}: {@code {"error":{"code","message","traceId"}}}. */
public record ErrorDetail(
        @JsonProperty("code") String code,
        @JsonProperty("message") String message,
        @JsonProperty("traceId") String traceId,

        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("actions")
        List<ErrorAction> actions,

        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("retryAfterSeconds")
        Integer retryAfterSeconds) {

    public ErrorDetail(String code, String message, String traceId) {
        this(code, message, traceId, null, null);
    }

    public static ErrorDetail of(ErrorCode errorCode, String message, String traceId) {
        return new ErrorDetail(errorCode.code(), message, traceId);
    }

    public static ErrorDetail of(
            ErrorCode errorCode, String message, String traceId, List<ErrorAction> actions, Integer retryAfterSeconds) {
        return new ErrorDetail(errorCode.code(), message, traceId, actions, retryAfterSeconds);
    }
}
