package com.bookfriend.gateway.port;

import java.util.Set;

/** Read-only subscription entitlement lookup for the request path (billing implements). */
public interface EntitlementQuery {

    boolean isModelAllowed(long userId, String modelId);

    /** Limits of the active plan, or {@code null} when the user has no active subscription. */
    PlanLimits activePlanLimits(long userId);

    /**
     * MONEY-7: one-shot entitlement snapshot for a single request. Callers that need both the
     * model whitelist and the plan limits fetch this once instead of re-reading subscription and
     * plan on every check.
     */
    EntitlementSnapshot snapshot(long userId);

    record PlanLimits(int maxConcurrency, int rpmLimit, int tpmLimit) {}

    /**
     * @param limits active plan limits, or {@code null} when the reader has no active plan
     * @param allowedModels allowed model ids, or {@code null} when every model is allowed
     */
    record EntitlementSnapshot(PlanLimits limits, Set<String> allowedModels) {

        public boolean allowsModel(String modelId) {
            return allowedModels == null || allowedModels.contains(modelId);
        }
    }
}
