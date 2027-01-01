package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.port.EntitlementQuery;
import org.springframework.stereotype.Service;

/** Billing-owned adapter for {@link EntitlementQuery}. */
@Service
public class EntitlementQueryImpl implements EntitlementQuery {

    private final EntitlementService entitlementService;

    public EntitlementQueryImpl(EntitlementService entitlementService) {
        this.entitlementService = entitlementService;
    }

    @Override
    public boolean isModelAllowed(long userId, String modelId) {
        return entitlementService.isModelAllowed(userId, modelId);
    }

    @Override
    public EntitlementSnapshot snapshot(long userId) {
        return entitlementService.snapshot(userId);
    }

    @Override
    public PlanLimits activePlanLimits(long userId) {
        PlanRow plan = entitlementService.findActivePlan(userId);
        if (plan == null) {
            return null;
        }
        return new PlanLimits(plan.getMaxConcurrency(), plan.getRpmLimit(), plan.getTpmLimit());
    }
}
