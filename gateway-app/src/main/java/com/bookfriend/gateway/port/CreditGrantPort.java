package com.bookfriend.gateway.port;

import java.time.Instant;

/** Billing-owned credit-grant lookups/mutations needed by payment fulfilment and refunds. */
public interface CreditGrantPort {

    /** Locks the grant written for a payment order ({@code pay:<orderNo>}); {@code null} when none. */
    GrantSnapshot findGrantForPaymentForUpdate(String orderNo);

    void markRefunded(long grantId, String refundNo, Instant now);

    record GrantSnapshot(long id, String bucket, long amountMicros, long remainingMicros, Instant refundedAt) {}
}
