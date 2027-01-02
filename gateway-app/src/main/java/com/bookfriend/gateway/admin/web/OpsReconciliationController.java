package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.admin.service.OpsReconciliationService;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.reconciliation.model.ReconciliationItemRow;
import com.bookfriend.gateway.reconciliation.model.ReconciliationRunRow;
import com.bookfriend.gateway.reconciliation.service.ReconciliationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Ops reconciliation APIs: trigger runs, inspect runs/items and resolve OPEN diffs. */
@RestController
@RequestMapping("/api/ops/reconciliation")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Reconciliation", description = "日终对账（USAGE/LEDGER/PAYMENT）与差异处置")
public class OpsReconciliationController {

    private final OpsReconciliationService opsReconciliationService;
    private final ReconciliationService reconciliationService;

    public OpsReconciliationController(
            OpsReconciliationService opsReconciliationService, ReconciliationService reconciliationService) {
        this.opsReconciliationService = opsReconciliationService;
        this.reconciliationService = reconciliationService;
    }

    @PostMapping("/runs")
    @Operation(summary = "手动触发对账（kind=USAGE/LEDGER/PAYMENT，bizDate 默认昨日；幂等）")
    public OpsReconciliationService.RunResponse run(
            @AuthenticationPrincipal AuthPrincipal principal, @Valid @RequestBody RunRequest request) {
        return opsReconciliationService.run(principal.userId(), request.kind(), request.bizDate());
    }

    @GetMapping("/runs")
    @Operation(summary = "查询对账运行记录")
    public com.bookfriend.gateway.reconciliation.service.ReconciliationService.Page<ReconciliationRunRow> runs(
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate bizDate,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return opsReconciliationService.listRuns(kind, bizDate, beforeId, limit);
    }

    @GetMapping("/items")
    @Operation(summary = "查询对账差异明细（keyset 分页）")
    public com.bookfriend.gateway.reconciliation.service.ReconciliationService.Page<ReconciliationItemRow> items(
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String requestId,
            @RequestParam(required = false) String orderNo,
            @RequestParam(required = false) Long runId,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return opsReconciliationService.listItems(kind, status, type, requestId, orderNo, runId, beforeId, limit);
    }

    @GetMapping("/items/{id}")
    @Operation(summary = "查看单条对账差异")
    public ReconciliationItemRow item(@PathVariable long id) {
        return opsReconciliationService.getItem(id);
    }

    @PostMapping("/items/{id}/resolve")
    @Operation(summary = "处置差异（CONFIRM 确认 / IGNORE 忽略并说明；必填说明并写审计）")
    public ReconciliationItemRow resolve(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long id,
            @Valid @RequestBody ResolveRequest request) {
        return reconciliationService.resolveItem(principal.userId(), id, request.action(), request.note());
    }

    public record RunRequest(@NotBlank String kind, LocalDate bizDate) {}

    public record ResolveRequest(
            @NotBlank String action,
            @NotBlank @Size(max = 255) String note) {}
}
