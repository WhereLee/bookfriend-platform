package com.bookfriend.gateway.port;

/** Read-only wallet query used by notification thresholds (implemented by wallet). */
public interface WalletBalanceQuery {

    /** Total available credit ({@code sub + pack balance - held}) in micros, or {@code null} if no wallet row. */
    Long availableMicros(long userId);
}
