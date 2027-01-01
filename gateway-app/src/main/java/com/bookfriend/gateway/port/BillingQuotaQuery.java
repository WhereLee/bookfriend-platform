package com.bookfriend.gateway.port;

import java.time.Instant;

/** Read-only subscription/plan snapshot for quota warnings (implemented by billing). */
public interface BillingQuotaQuery {

    /** Currently active subscription quota, or {@code null} when the user has no active subscription. */
    QuotaSnapshot activeQuota(long userId);

    record QuotaSnapshot(
            long subscriptionId, String planName, long includedMicros, Instant periodStart, Instant periodEnd) {}
}
