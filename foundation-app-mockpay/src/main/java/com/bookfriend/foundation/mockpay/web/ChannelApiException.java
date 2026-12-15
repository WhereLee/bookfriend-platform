package com.bookfriend.foundation.mockpay.web;

import org.springframework.http.HttpStatus;

public class ChannelApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public ChannelApiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static ChannelApiException validation(String message) {
        return new ChannelApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
    }

    public static ChannelApiException badRequest(String message) {
        return new ChannelApiException(HttpStatus.BAD_REQUEST, "BAD_REQUEST", message);
    }

    public static ChannelApiException notFound(String message) {
        return new ChannelApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", message);
    }

    public static ChannelApiException stateConflict(String message) {
        return new ChannelApiException(HttpStatus.CONFLICT, "STATE_CONFLICT", message);
    }

    public static ChannelApiException idempotencyConflict(String message) {
        return new ChannelApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", message);
    }
}
