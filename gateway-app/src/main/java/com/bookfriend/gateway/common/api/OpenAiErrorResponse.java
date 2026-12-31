package com.bookfriend.gateway.common.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** OpenAI-compatible error body used by {@code /v1/*}: {@code {"error":{"message","type","code","param"}}}. */
public record OpenAiErrorResponse(@JsonProperty("error") Detail error) {

    public record Detail(
            @JsonProperty("message") String message,
            @JsonProperty("type") String type,
            @JsonProperty("code") String code,
            @JsonProperty("param") Object param,

            @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("actions")
            List<ErrorAction> actions,

            @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("retryAfterSeconds")
            Integer retryAfterSeconds) {}

    public static OpenAiErrorResponse of(ErrorCode errorCode, String message) {
        return of(errorCode, message, null, null);
    }

    public static OpenAiErrorResponse of(
            ErrorCode errorCode, String message, List<ErrorAction> actions, Integer retryAfterSeconds) {
        String text = message == null || message.isBlank() ? errorCode.defaultMessage() : message;
        return new OpenAiErrorResponse(
                new Detail(text, errorCode.openAiType(), errorCode.code(), null, actions, retryAfterSeconds));
    }
}
