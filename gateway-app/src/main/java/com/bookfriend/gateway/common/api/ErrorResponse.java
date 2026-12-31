package com.bookfriend.gateway.common.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** Top-level error response body. */
public record ErrorResponse(@JsonProperty("error") ErrorDetail error) {

    public static ErrorResponse of(ErrorCode errorCode, String message, String traceId) {
        return new ErrorResponse(ErrorDetail.of(errorCode, message, traceId));
    }

    public static ErrorResponse of(
            ErrorCode errorCode, String message, String traceId, List<ErrorAction> actions, Integer retryAfterSeconds) {
        return new ErrorResponse(ErrorDetail.of(errorCode, message, traceId, actions, retryAfterSeconds));
    }
}
