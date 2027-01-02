package com.bookfriend.gateway.port;

/**
 * Port-level failure from a payment channel call: carries the channel/transport code and whether
 * the channel was unavailable (transport) versus a business rejection, so callers can map errors
 * and record renewal-failure reasons without touching the payment-internal exception type.
 */
public class PaymentChannelFailure extends RuntimeException {

    private final String code;
    private final boolean unavailable;

    public PaymentChannelFailure(String code, String message, boolean unavailable) {
        super(message);
        this.code = code;
        this.unavailable = unavailable;
    }

    public String code() {
        return code;
    }

    public boolean unavailable() {
        return unavailable;
    }
}
