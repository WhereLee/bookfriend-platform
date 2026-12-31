package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.common.api.ErrorCode;

/** Business rejection of a verified callback; carries the stored {@code payment_callbacks.result} tag. */
public class CallbackRejectedException extends RuntimeException {

    private final String result;
    private final ErrorCode errorCode;

    public CallbackRejectedException(String result, ErrorCode errorCode, String message) {
        super(message);
        this.result = result;
        this.errorCode = errorCode;
    }

    public String result() {
        return result;
    }

    public ErrorCode errorCode() {
        return errorCode;
    }
}
