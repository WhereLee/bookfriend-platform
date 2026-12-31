package com.bookfriend.gateway.wallet.service;

/** Raised when a wallet mutation breaks a money invariant (row counts, held >= cost, balances). */
public class SettleInvariantViolationException extends RuntimeException {

    private final String requestId;
    private final long userId;

    public SettleInvariantViolationException(String requestId, long userId, String message) {
        super(message);
        this.requestId = requestId;
        this.userId = userId;
    }

    public String requestId() {
        return requestId;
    }

    public long userId() {
        return userId;
    }
}
