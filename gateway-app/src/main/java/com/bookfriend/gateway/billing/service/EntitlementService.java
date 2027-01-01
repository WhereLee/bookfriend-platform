package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.billing.model.SubscriptionRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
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
     * Model whitelist check: no active plan or a null/empty {@code allowed_models_json} allows all
     * models; otherwise only the listed model ids are allowed.
     */
    public boolean isModelAllowed(long userId, String modelId) {
        PlanRow plan = findActivePlan(userId);
        if (plan == null) {
            return true;
        }
        String json = plan.getAllowedModelsJson();
        if (json == null || json.isBlank() || "null".equals(json.trim())) {
            return true;
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            if (!root.isArray()) {
                throw new IllegalStateException("plans.allowed_models_json must be a JSON array");
            }
            for (JsonNode node : root) {
                if (node.isTextual() && node.asText().equals(modelId)) {
                    return true;
                }
            }
            return false;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("invalid allowed_models_json for plan " + plan.getCode(), e);
        }
    }
}
