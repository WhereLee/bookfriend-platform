package com.bookfriend.foundation.payment.channel;

public class PaymentChannelException extends RuntimeException {

    public enum Kind {
        TIMEOUT, UNAVAILABLE, REJECTED, UNKNOWN, CIRCUIT_OPEN
    }

    private final Kind kind;
    private final int httpStatus;

    public PaymentChannelException(Kind kind, String message, int httpStatus) {
        super(message);
        this.kind = kind;
        this.httpStatus = httpStatus;
    }

    public PaymentChannelException(Kind kind, String message, int httpStatus, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.httpStatus = httpStatus;
    }

    public Kind kind() {
        return kind;
    }

    public int httpStatus() {
        return httpStatus;
    }
}
