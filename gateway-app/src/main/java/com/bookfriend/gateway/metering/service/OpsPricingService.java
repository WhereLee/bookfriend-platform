package com.bookfriend.gateway.metering.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.config.GatewayProperties;
import com.bookfriend.gateway.metering.mapper.PricingRuleMapper;
import com.bookfriend.gateway.metering.model.PricingRuleRow;
import com.bookfriend.gateway.port.OpsScopeGuard;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ops price-version management. Rules are append-only: a change always inserts a new version with
 * its own {@code effective_from}; existing rows and historical request snapshots are never edited.
 */
@Service
@PreAuthorize("hasRole('OPS')")
public class OpsPricingService {

    private static final Logger log = LoggerFactory.getLogger(OpsPricingService.class);

    private final PricingRuleMapper pricingRuleMapper;
    private final PricingService pricingService;
    private final GatewayProperties properties;
    private final OpsScopeGuard opsScope;
    private final Clock clock;

    public OpsPricingService(
            PricingRuleMapper pricingRuleMapper,
            PricingService pricingService,
            GatewayProperties properties,
            OpsScopeGuard opsScope,
            Clock clock) {
        this.pricingRuleMapper = pricingRuleMapper;
        this.pricingService = pricingService;
        this.properties = properties;
        this.opsScope = opsScope;
        this.clock = clock;
    }

    public List<RuleView> list(String model) {
        return list(model, null);
    }

    /**
     * OPS-15: the pricing rule list no longer hardcodes LIMIT 500 — callers pass an explicit
     * bounded limit (default 200, max 500) and an out-of-range value is rejected with 400.
     */
    public List<RuleView> list(String model, Integer limit) {
        int size = limit == null ? 200 : limit;
        if (size < 1 || size > 500) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "limit 必须在 1 到 500 之间");
        }
        String filter = model == null || model.isBlank() ? null : model.trim();
        return pricingRuleMapper.selectAll(filter, size).stream()
                .map(OpsPricingService::view)
                .toList();
    }

    @Transactional(rollbackFor = Exception.class)
    @AuditLog(
            action = "PRICING_RULE_CREATE",
            targetType = "PRICING_RULE",
            targetId = "#result != null ? #result.id() : #p1.model()",
            before = "#p1")
    public RuleView create(long operatorId, @NotNull CreateRuleRequest request) {
        opsScope.requireAny("ADMIN");
        long maxPrice = properties.getOps().getMaxPriceMicrosPerMillion();
        if (request.inputPriceMicrosPerMillion() < 0
                || request.inputPriceMicrosPerMillion() > maxPrice
                || request.outputPriceMicrosPerMillion() < 0
                || request.outputPriceMicrosPerMillion() > maxPrice) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "单价必须在 0 到 " + maxPrice + " micros/百万 token 之间");
        }
        Instant now = clock.instant();
        Instant effectiveFrom =
                (request.effectiveFrom() == null ? now : request.effectiveFrom()).truncatedTo(ChronoUnit.MILLIS);
        PricingRuleRow row = new PricingRuleRow();
        row.setModel(request.model().trim());
        row.setInputPriceMicrosPerMillion(request.inputPriceMicrosPerMillion());
        row.setOutputPriceMicrosPerMillion(request.outputPriceMicrosPerMillion());
        row.setEffectiveFrom(effectiveFrom);
        row.setCreatedBy(operatorId);
        row.setCreatedAt(now);
        try {
            pricingRuleMapper.insert(row);
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.CONFLICT, "该模型在此生效时间已存在价格版本");
        }
        pricingService.evict(row.getModel());
        log.info(
                "pricing rule version created",
                StructuredArguments.kv("event", "pricing_rule_created"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("ruleId", row.getId()),
                StructuredArguments.kv("model", row.getModel()),
                StructuredArguments.kv("inputPriceMicrosPerMillion", row.getInputPriceMicrosPerMillion()),
                StructuredArguments.kv("outputPriceMicrosPerMillion", row.getOutputPriceMicrosPerMillion()),
                StructuredArguments.kv("operatorId", operatorId));
        return view(row);
    }

    private static RuleView view(PricingRuleRow row) {
        return new RuleView(
                row.getId(),
                row.getModel(),
                row.getInputPriceMicrosPerMillion(),
                row.getOutputPriceMicrosPerMillion(),
                row.getEffectiveFrom(),
                row.getCreatedBy(),
                row.getCreatedAt());
    }

    public record CreateRuleRequest(
            @NotBlank @Size(max = 64) String model,
            @NotNull @Min(0) Long inputPriceMicrosPerMillion,
            @NotNull @Min(0) Long outputPriceMicrosPerMillion,
            Instant effectiveFrom) {}

    public record RuleView(
            Long id,
            String model,
            long inputPriceMicrosPerMillion,
            long outputPriceMicrosPerMillion,
            Instant effectiveFrom,
            Long createdBy,
            Instant createdAt) {}
}
