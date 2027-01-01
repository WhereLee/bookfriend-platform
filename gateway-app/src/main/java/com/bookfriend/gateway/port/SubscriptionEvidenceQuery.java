package com.bookfriend.gateway.port;

import java.time.Instant;

/** Read-only latest-subscription snapshot (billing implements). */
public interface SubscriptionEvidenceQuery {

    SubscriptionSnapshot latest(long userId);

    record SubscriptionSnapshot(
            Long subscriptionId,
            String status,
            boolean autoRenew,
            Instant periodStart,
            Instant periodEnd,
            Long pendingPlanId) {}
}
