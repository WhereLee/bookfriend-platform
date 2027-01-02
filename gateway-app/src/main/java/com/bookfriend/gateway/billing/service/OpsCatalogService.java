package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.aop.AuditBeforeContext;
import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.billing.mapper.CreditPackMapper;
import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.CreditPackRow;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.config.MetadataCache;
import com.bookfriend.gateway.port.OpsScopeGuard;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ops catalog management for subscription plans and credit packs. Existing subscriptions keep their
 * plan reference; new orders read the updated catalog immediately.
 */
@Service
@PreAuthorize("hasRole('OPS')")
public class OpsCatalogService {

    private static final Logger log = LoggerFactory.getLogger(OpsCatalogService.class);
    private static final String ACTIVE = "ACTIVE";
    private static final String INACTIVE = "INACTIVE";

    private final PlanMapper planMapper;
    private final CreditPackMapper creditPackMapper;
    private final SubscriptionMapper subscriptionMapper;
    private final ObjectMapper objectMapper;
    private final MetadataCache metadataCache;
    private final OpsScopeGuard opsScope;
    private final Clock clock;

    public OpsCatalogService(
            PlanMapper planMapper,
            CreditPackMapper creditPackMapper,
            SubscriptionMapper subscriptionMapper,
            ObjectMapper objectMapper,
            MetadataCache metadataCache,
            OpsScopeGuard opsScope,
            Clock clock) {
        this.planMapper = planMapper;
        this.creditPackMapper = creditPackMapper;
        this.subscriptionMapper = subscriptionMapper;
        this.objectMapper = objectMapper;
        this.metadataCache = metadataCache;
        this.opsScope = opsScope;
        this.clock = clock;
    }

    public List<PlanView> listPlans() {
        return planMapper.selectAll().stream().map(this::planView).toList();
    }

    @Transactional(rollbackFor = Exception.class)
    @AuditLog(
            action = "PLAN_CREATE",
            targetType = "PLAN",
            targetId = "#result != null ? #result.id() : #p1.code()",
            before = "#p1")
    public PlanView createPlan(long operatorId, @NotNull CreatePlanRequest request) {
        opsScope.requireAny("ADMIN");
        PlanRow row = new PlanRow();
        row.setCode(request.code());
        row.setName(request.name());
        row.setPriceCents(request.priceCents());
        row.setPeriodDays(request.periodDays());
        row.setIncludedMicros(request.includedMicros());
        row.setMaxConcurrency(request.maxConcurrency());
        row.setRpmLimit(request.rpmLimit());
        row.setTpmLimit(request.tpmLimit());
        row.setAllowedModelsJson(serializeAllowedModels(request.allowedModels()));
        row.setStatus(request.status() == null ? ACTIVE : request.status());
        row.setCreatedAt(clock.instant());
        validatePlan(row);
        try {
            planMapper.insert(row);
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.CONFLICT, "套餐编码已存在");
        }
        log.info(
                "plan created",
                StructuredArguments.kv("event", "plan_created"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("planId", row.getId()),
                StructuredArguments.kv("code", row.getCode()),
                StructuredArguments.kv("operatorId", operatorId));
        metadataCache.invalidate(ErrorActionService.CACHE_PLAN_CODES);
        return planView(row);
    }

    @Transactional(rollbackFor = Exception.class)
    @AuditLog(action = "PLAN_UPDATE", targetType = "PLAN", targetId = "#p1")
    public PlanView updatePlan(long operatorId, long planId, @NotNull UpdatePlanRequest request) {
        opsScope.requireAny("ADMIN");
        PlanRow row = planMapper.selectById(planId);
        if (row == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "套餐不存在");
        }
        // OPS-9: audit before = the stored plan row.
        java.util.Map<String, Object> before = new java.util.LinkedHashMap<>();
        before.put("name", row.getName());
        before.put("priceCents", row.getPriceCents());
        before.put("periodDays", row.getPeriodDays());
        before.put("includedMicros", row.getIncludedMicros());
        before.put("maxConcurrency", row.getMaxConcurrency());
        before.put("rpmLimit", row.getRpmLimit());
        before.put("tpmLimit", row.getTpmLimit());
        before.put("allowedModelsJson", row.getAllowedModelsJson());
        before.put("status", row.getStatus());
        AuditBeforeContext.set(before);
        if (request.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "至少需要提供一个可修改字段");
        }
        // OPS-1: commercial terms and deactivation cannot silently change live subscriptions. A
        // plan with active subscriptions is effectively immutable except for its display name;
        // operators must create a new plan (new code) and let existing subscriptions run out.
        boolean termsChanged = (request.priceCents() != null && request.priceCents() != row.getPriceCents())
                || (request.periodDays() != null && request.periodDays() != row.getPeriodDays())
                || (request.includedMicros() != null && request.includedMicros() != row.getIncludedMicros())
                || (request.maxConcurrency() != null && request.maxConcurrency() != row.getMaxConcurrency())
                || (request.rpmLimit() != null && request.rpmLimit() != row.getRpmLimit())
                || (request.tpmLimit() != null && request.tpmLimit() != row.getTpmLimit())
                || (request.allowedModels() != null
                        && !serializeAllowedModels(request.allowedModels()).equals(row.getAllowedModelsJson()))
                || (request.status() != null && !request.status().equals(row.getStatus()));
        if (termsChanged) {
            long activeSubscriptions = subscriptionMapper.countActiveByPlanId(planId);
            if (activeSubscriptions > 0) {
                throw new ApiException(
                        ErrorCode.CONFLICT,
                        "该套餐仍有 " + activeSubscriptions + " 个在售订阅，不能修改价格/额度/限流/模型或上下架；请新建套餐（新编码）后引导变更");
            }
        }
        if (request.name() != null) {
            row.setName(request.name());
        }
        if (request.priceCents() != null) {
            row.setPriceCents(request.priceCents());
        }
        if (request.periodDays() != null) {
            row.setPeriodDays(request.periodDays());
        }
        if (request.includedMicros() != null) {
            row.setIncludedMicros(request.includedMicros());
        }
        if (request.maxConcurrency() != null) {
            row.setMaxConcurrency(request.maxConcurrency());
        }
        if (request.rpmLimit() != null) {
            row.setRpmLimit(request.rpmLimit());
        }
        if (request.tpmLimit() != null) {
            row.setTpmLimit(request.tpmLimit());
        }
        if (request.allowedModels() != null) {
            row.setAllowedModelsJson(serializeAllowedModels(request.allowedModels()));
        }
        if (request.status() != null) {
            row.setStatus(request.status());
        }
        validatePlan(row);
        int updated = planMapper.update(row);
        if (updated != 1) {
            // OPS-8: version mismatch means another operator edited the plan concurrently.
            throw new ApiException(ErrorCode.VERSION_CONFLICT);
        }
        log.info(
                "plan updated",
                StructuredArguments.kv("event", "plan_updated"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("planId", planId),
                StructuredArguments.kv("operatorId", operatorId));
        metadataCache.invalidate(ErrorActionService.CACHE_PLAN_CODES);
        return planView(row);
    }

    public List<PackView> listPacks() {
        return creditPackMapper.selectAll().stream()
                .map(OpsCatalogService::packView)
                .toList();
    }

    @Transactional(rollbackFor = Exception.class)
    @AuditLog(
            action = "CREDIT_PACK_CREATE",
            targetType = "CREDIT_PACK",
            targetId = "#result != null ? #result.id() : #p1.code()",
            before = "#p1")
    public PackView createPack(long operatorId, @NotNull CreatePackRequest request) {
        opsScope.requireAny("ADMIN");
        CreditPackRow row = new CreditPackRow();
        row.setCode(request.code());
        row.setName(request.name());
        row.setPriceCents(request.priceCents());
        row.setIncludedMicros(request.includedMicros());
        row.setStatus(request.status() == null ? ACTIVE : request.status());
        row.setCreatedAt(clock.instant());
        validatePack(row);
        try {
            creditPackMapper.insert(row);
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.CONFLICT, "额度包编码已存在");
        }
        log.info(
                "credit pack created",
                StructuredArguments.kv("event", "credit_pack_created"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("packId", row.getId()),
                StructuredArguments.kv("code", row.getCode()),
                StructuredArguments.kv("operatorId", operatorId));
        metadataCache.invalidate(ErrorActionService.CACHE_PACK_CODES);
        return packView(row);
    }

    @Transactional(rollbackFor = Exception.class)
    @AuditLog(action = "CREDIT_PACK_UPDATE", targetType = "CREDIT_PACK", targetId = "#p1")
    public PackView updatePack(long operatorId, long packId, @NotNull UpdatePackRequest request) {
        opsScope.requireAny("ADMIN");
        CreditPackRow row = creditPackMapper.selectById(packId);
        if (row == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "额度包不存在");
        }
        // OPS-9: audit before = the stored pack row.
        java.util.Map<String, Object> before = new java.util.LinkedHashMap<>();
        before.put("name", row.getName());
        before.put("priceCents", row.getPriceCents());
        before.put("includedMicros", row.getIncludedMicros());
        before.put("status", row.getStatus());
        AuditBeforeContext.set(before);
        if (request.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "至少需要提供一个可修改字段");
        }
        if (request.name() != null) {
            row.setName(request.name());
        }
        if (request.priceCents() != null) {
            row.setPriceCents(request.priceCents());
        }
        if (request.includedMicros() != null) {
            row.setIncludedMicros(request.includedMicros());
        }
        if (request.status() != null) {
            row.setStatus(request.status());
        }
        validatePack(row);
        int updated = creditPackMapper.update(row);
        if (updated != 1) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT);
        }
        log.info(
                "credit pack updated",
                StructuredArguments.kv("event", "credit_pack_updated"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("packId", packId),
                StructuredArguments.kv("operatorId", operatorId));
        metadataCache.invalidate(ErrorActionService.CACHE_PACK_CODES);
        return packView(row);
    }

    private void validatePlan(PlanRow row) {
        if (row.getName() == null || row.getName().isBlank() || row.getName().length() > 64) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "name 不能为空且不超过 64 字");
        }
        if (row.getPriceCents() < 0) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "priceCents 不能为负");
        }
        if (row.getPeriodDays() < 1 || row.getPeriodDays() > 3650) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "periodDays 必须在 1 到 3650 之间");
        }
        if (row.getIncludedMicros() < 0) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "includedMicros 不能为负");
        }
        if (row.getMaxConcurrency() < 1
                || row.getMaxConcurrency() > 10000
                || row.getRpmLimit() < 1
                || row.getRpmLimit() > 1_000_000
                || row.getTpmLimit() < 1
                || row.getTpmLimit() > 1_000_000_000) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "限流参数超出允许范围");
        }
        requireValidStatus(row.getStatus());
    }

    private void validatePack(CreditPackRow row) {
        if (row.getName() == null || row.getName().isBlank() || row.getName().length() > 64) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "name 不能为空且不超过 64 字");
        }
        if (row.getPriceCents() < 0) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "priceCents 不能为负");
        }
        if (row.getIncludedMicros() <= 0) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "includedMicros 必须大于 0");
        }
        requireValidStatus(row.getStatus());
    }

    private static void requireValidStatus(String status) {
        if (!ACTIVE.equals(status) && !INACTIVE.equals(status)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "status 仅支持 ACTIVE 或 INACTIVE");
        }
    }

    private String serializeAllowedModels(List<String> allowedModels) {
        if (allowedModels == null) {
            return null;
        }
        List<String> cleaned = new ArrayList<>();
        for (String model : allowedModels) {
            if (model == null || model.isBlank() || model.length() > 64) {
                throw new ApiException(ErrorCode.INVALID_REQUEST, "allowedModels 含空值或过长的模型 id");
            }
            String trimmed = model.trim();
            if (!cleaned.contains(trimmed)) {
                cleaned.add(trimmed);
            }
        }
        if (cleaned.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(cleaned);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize allowedModels", e);
        }
    }

    private List<String> parseAllowedModels(String json) {
        if (json == null || json.isBlank() || "null".equals(json.trim())) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            if (!root.isArray()) {
                throw new IllegalStateException("plans.allowed_models_json must be a JSON array");
            }
            List<String> models = new ArrayList<>();
            for (JsonNode node : root) {
                if (node.isTextual()) {
                    models.add(node.asText());
                }
            }
            return models;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("invalid allowed_models_json", e);
        }
    }

    private PlanView planView(PlanRow row) {
        return new PlanView(
                row.getId(),
                row.getCode(),
                row.getName(),
                row.getPriceCents(),
                row.getPeriodDays(),
                row.getIncludedMicros(),
                row.getMaxConcurrency(),
                row.getRpmLimit(),
                row.getTpmLimit(),
                parseAllowedModels(row.getAllowedModelsJson()),
                row.getStatus(),
                row.getCreatedAt());
    }

    private static PackView packView(CreditPackRow row) {
        return new PackView(
                row.getId(),
                row.getCode(),
                row.getName(),
                row.getPriceCents(),
                row.getIncludedMicros(),
                row.getStatus(),
                row.getCreatedAt());
    }

    public record CreatePlanRequest(
            @NotBlank @Pattern(regexp = "[a-z0-9][a-z0-9-]{2,31}")
            String code,

            @NotBlank @Size(max = 64) String name,
            @NotNull @Min(0) Long priceCents,
            @NotNull @Min(1) @Max(3650) Integer periodDays,
            @NotNull @Min(0) Long includedMicros,
            @NotNull @Min(1) @Max(10000) Integer maxConcurrency,
            @NotNull @Min(1) @Max(1000000) Integer rpmLimit,
            @NotNull @Min(1) @Max(1000000000) Integer tpmLimit,
            List<String> allowedModels,
            String status) {}

    public record UpdatePlanRequest(
            @Size(max = 64) String name,
            @Min(0) Long priceCents,
            @Min(1) @Max(3650) Integer periodDays,
            @Min(0) Long includedMicros,
            @Min(1) @Max(10000) Integer maxConcurrency,
            @Min(1) @Max(1000000) Integer rpmLimit,
            @Min(1) @Max(1000000000) Integer tpmLimit,
            List<String> allowedModels,
            String status) {

        public boolean isEmpty() {
            return name == null
                    && priceCents == null
                    && periodDays == null
                    && includedMicros == null
                    && maxConcurrency == null
                    && rpmLimit == null
                    && tpmLimit == null
                    && allowedModels == null
                    && status == null;
        }
    }

    public record CreatePackRequest(
            @NotBlank @Pattern(regexp = "[a-z0-9][a-z0-9-]{2,31}")
            String code,

            @NotBlank @Size(max = 64) String name,
            @NotNull @Min(0) Long priceCents,
            @NotNull @Min(1) Long includedMicros,
            String status) {}

    public record UpdatePackRequest(
            @Size(max = 64) String name,
            @Min(0) Long priceCents,
            @Min(1) Long includedMicros,
            String status) {

        public boolean isEmpty() {
            return name == null && priceCents == null && includedMicros == null && status == null;
        }
    }

    public record PlanView(
            Long id,
            String code,
            String name,
            long priceCents,
            int periodDays,
            long includedMicros,
            int maxConcurrency,
            int rpmLimit,
            int tpmLimit,
            List<String> allowedModels,
            String status,
            Instant createdAt) {}

    public record PackView(
            Long id,
            String code,
            String name,
            long priceCents,
            long includedMicros,
            String status,
            Instant createdAt) {}
}
