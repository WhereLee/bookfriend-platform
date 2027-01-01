package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.billing.service.OpsCatalogService;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.metering.service.OpsPricingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Ops catalog APIs: append-only price versions, subscription plans and credit packs. */
@RestController
@RequestMapping("/api/ops")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Catalog", description = "价格版本、套餐与额度包配置")
public class OpsCatalogController {

    private final OpsPricingService pricingService;
    private final OpsCatalogService catalogService;

    public OpsCatalogController(OpsPricingService pricingService, OpsCatalogService catalogService) {
        this.pricingService = pricingService;
        this.catalogService = catalogService;
    }

    @GetMapping("/pricing-rules")
    @Operation(summary = "查询价格版本（只增不改）")
    public List<OpsPricingService.RuleView> pricingRules(@RequestParam(required = false) String model) {
        return pricingService.list(model);
    }

    @PostMapping("/pricing-rules")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "新增价格版本（不影响历史请求快照）")
    public OpsPricingService.RuleView createPricingRule(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody OpsPricingService.CreateRuleRequest request) {
        return pricingService.create(principal.userId(), request);
    }

    @GetMapping("/plans")
    @Operation(summary = "列出全部套餐（含已下架）")
    public List<OpsCatalogService.PlanView> plans() {
        return catalogService.listPlans();
    }

    @PostMapping("/plans")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "创建套餐")
    public OpsCatalogService.PlanView createPlan(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody OpsCatalogService.CreatePlanRequest request) {
        return catalogService.createPlan(principal.userId(), request);
    }

    @PatchMapping("/plans/{id}")
    @Operation(summary = "更新套餐（编码不可变）")
    public OpsCatalogService.PlanView updatePlan(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long id,
            @Valid @RequestBody OpsCatalogService.UpdatePlanRequest request) {
        return catalogService.updatePlan(principal.userId(), id, request);
    }

    @GetMapping("/credit-packs")
    @Operation(summary = "列出全部额度包（含已下架）")
    public List<OpsCatalogService.PackView> packs() {
        return catalogService.listPacks();
    }

    @PostMapping("/credit-packs")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "创建额度包")
    public OpsCatalogService.PackView createPack(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody OpsCatalogService.CreatePackRequest request) {
        return catalogService.createPack(principal.userId(), request);
    }

    @PatchMapping("/credit-packs/{id}")
    @Operation(summary = "更新额度包（编码不可变）")
    public OpsCatalogService.PackView updatePack(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long id,
            @Valid @RequestBody OpsCatalogService.UpdatePackRequest request) {
        return catalogService.updatePack(principal.userId(), id, request);
    }
}
