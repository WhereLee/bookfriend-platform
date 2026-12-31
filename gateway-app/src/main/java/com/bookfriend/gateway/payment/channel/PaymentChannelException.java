package com.bookfriend.gateway.payment.channel;

/** Failure raised by a {@link PaymentChannel} adapter: either transport unavailable or a channel business code. */
public class PaymentChannelException extends RuntimeException {

    private final String code;
    private final boolean unavailable;

    private PaymentChannelException(String code, String message, boolean unavailable) {
        super(message);
        this.code = code;
        this.unavailable = unavailable;
    }

    public static PaymentChannelException unavailable(String code, String message) {
        return new PaymentChannelException(code, message, true);
    }

    public static PaymentChannelException business(String code, String message) {
        return new PaymentChannelException(code, message, false);
    }

    public String code() {
        return code;
    }

    public boolean unavailable() {
        return unavailable;
    }
}
