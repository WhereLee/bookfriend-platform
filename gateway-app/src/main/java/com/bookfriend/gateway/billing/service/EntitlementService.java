package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.billing.model.SubscriptionRow;
import com.bookfriend.gateway.port.EntitlementQuery;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Resolves a reader's active plan and the entitlement derived from it (limits, allowed models). */
@Service
public class EntitlementService {

    private static final String STATUS_ACTIVE = "ACTIVE";

    private final SubscriptionMapper subscriptionMapper;
    private final PlanMapper planMapper;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public EntitlementService(
            SubscriptionMapper subscriptionMapper, PlanMapper planMapper, ObjectMapper objectMapper, Clock clock) {
        this.subscriptionMapper = subscriptionMapper;
        this.planMapper = planMapper;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /** Returns the active plan of the reader, or {@code null} when there is no active subscription. */
    public PlanRow findActivePlan(long userId) {
        SubscriptionRow subscription = subscriptionMapper.selectActiveByUserId(userId, clock.instant());
        if (subscription == null) {
            return null;
        }
        PlanRow plan = planMapper.selectById(subscription.getPlanId());
        return plan != null && STATUS_ACTIVE.equals(plan.getStatus()) ? plan : null;
    }

    /**
     * MONEY-7: resolves the active plan once and returns both the plan limits and the model
     * whitelist so a single request (or a single {@code /v1/models} listing) reads the database
     * once instead of re-querying for every model check.
     */
    public EntitlementQuery.EntitlementSnapshot snapshot(long userId) {
        PlanRow plan = findActivePlan(userId);
        if (plan == null) {
            return new EntitlementQuery.EntitlementSnapshot(null, null);
        }
        EntitlementQuery.PlanLimits limits =
                new EntitlementQuery.PlanLimits(plan.getMaxConcurrency(), plan.getRpmLimit(), plan.getTpmLimit());
        return new EntitlementQuery.EntitlementSnapshot(limits, allowedModels(plan));
    }

    /**
     * Model whitelist check: no active plan or a null/empty {@code allowed_models_json} allows all
     * models; otherwise only the listed model ids are allowed.
     */
    public boolean isModelAllowed(long userId, String modelId) {
        PlanRow plan = findActivePlan(userId);
        if (plan == null) {
            return true;
        }
        Set<String> allowed = allowedModels(plan);
        return allowed == null || allowed.contains(modelId);
    }

    /** Parses {@code allowed_models_json}; returns {@code null} when every model is allowed. */
    private Set<String> allowedModels(PlanRow plan) {
        String json = plan.getAllowedModelsJson();
        if (json == null || json.isBlank() || "null".equals(json.trim())) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            if (!root.isArray()) {
                throw new IllegalStateException("plans.allowed_models_json must be a JSON array");
            }
            Set<String> models = new LinkedHashSet<>();
            for (JsonNode node : root) {
                if (node.isTextual()) {
                    models.add(node.asText());
                }
            }
            return models;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("invalid allowed_models_json for plan " + plan.getCode(), e);
        }
    }
}
