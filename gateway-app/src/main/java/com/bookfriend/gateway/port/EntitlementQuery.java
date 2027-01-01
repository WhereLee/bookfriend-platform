package com.bookfriend.gateway.port;

/** Read-only subscription entitlement lookup for the request path (billing implements). */
public interface EntitlementQuery {

    boolean isModelAllowed(long userId, String modelId);

    /** Limits of the active plan, or {@code null} when the user has no active subscription. */
    PlanLimits activePlanLimits(long userId);

    record PlanLimits(int maxConcurrency, int rpmLimit, int tpmLimit) {}
}
