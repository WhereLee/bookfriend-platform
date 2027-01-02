package com.bookfriend.gateway.admin.web;

import com.bookfriend.gateway.admin.service.OpsApprovalService;
import com.bookfriend.gateway.admin.service.OpsQueryService;
import com.bookfriend.gateway.admin.service.OpsWalletAdjustmentService;
import com.bookfriend.gateway.billing.service.SubscriptionRenewalService;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.bookfriend.gateway.payment.service.OpsRefundService;
import com.bookfriend.gateway.payment.service.RefundService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Ops finance APIs: manual wallet adjustments, orders, refunds (idempotent + audited). */
@RestController
@RequestMapping("/api/ops")
@PreAuthorize("hasRole('OPS')")
@Tag(name = "Ops - Finance", description = "人工调账、支付订单与退款")
public class OpsFinanceController {

    private final OpsWalletAdjustmentService adjustmentService;
    private final OpsRefundService opsRefundService;
    private final OpsQueryService queryService;
    private final SubscriptionRenewalService renewalService;
    private final OpsApprovalService approvalService;

    public OpsFinanceController(
            OpsWalletAdjustmentService adjustmentService,
            OpsRefundService opsRefundService,
            OpsQueryService queryService,
            SubscriptionRenewalService renewalService,
            OpsApprovalService approvalService) {
        this.adjustmentService = adjustmentService;
        this.opsRefundService = opsRefundService;
        this.queryService = queryService;
        this.renewalService = renewalService;
        this.approvalService = approvalService;
    }

    @PostMapping("/wallet-adjustments")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "人工调账（原因必填、金额上限、幂等、写审计；可关联对账差异并自动处置）")
    public OpsWalletAdjustmentService.AdjustResult adjust(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody OpsWalletAdjustmentService.AdjustRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "缺少 Idempotency-Key 请求头");
        }
        return adjustmentService.adjust(principal.userId(), idempotencyKey.trim(), request);
    }

    @GetMapping("/approvals")
    @Operation(summary = "查询大额调账复核申请（keyset 分页，可按状态过滤）")
    public OpsApprovalService.Page<OpsApprovalService.ApprovalView> approvals(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return approvalService.list(status, beforeId, limit);
    }

    @PostMapping("/approvals/{approvalId}/approve")
    @Operation(summary = "复核通过大额调账（四眼原则：不能复核自己提交的申请）")
    public OpsWalletAdjustmentService.AdjustResult approve(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable long approvalId) {
        return approvalService.approve(principal.userId(), approvalId);
    }

    @PostMapping("/approvals/{approvalId}/reject")
    @Operation(summary = "复核驳回大额调账（四眼原则：不能复核自己提交的申请）")
    public OpsApprovalService.ApprovalView reject(
            @AuthenticationPrincipal AuthPrincipal principal, @PathVariable long approvalId) {
        return approvalService.reject(principal.userId(), approvalId);
    }

    @PostMapping("/subscriptions/{userId}/renew-now")
    @Operation(summary = "演示/支持：对已签约自动续费的订阅立即代扣续费（写审计）")
    public java.util.Map<String, Object> renewNow(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable long userId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        String status = idempotencyKey == null || idempotencyKey.isBlank()
                ? renewalService.renewNowByOps(principal.userId(), userId)
                : renewalService.renewNowByOpsIdempotent(principal.userId(), userId, idempotencyKey.trim());
        return java.util.Map.of("status", status);
    }

    @GetMapping("/orders")
    @Operation(summary = "查询支付订单（keyset 分页，可按状态/用户过滤）")
    public OpsQueryService.Page<OpsQueryService.OrderAdminView> orders(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return queryService.orders(status, userId, beforeId, limit);
    }

    @PostMapping("/orders/{orderNo}/refunds")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "运营发起退款（原因必填、幂等、审计）")
    public OpsRefundView refund(
            @AuthenticationPrincipal AuthPrincipal principal,
            @PathVariable String orderNo,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody OpsRefundRequest request) {
        RefundService.RefundView view = opsRefundService.applyRefund(
                principal.userId(),
                orderNo,
                request.amountFen(),
                request.reason(),
                idempotencyKey == null ? null : idempotencyKey.trim());
        return new OpsRefundView(
                view.refundNo(),
                view.orderNo(),
                view.amountFen(),
                view.status(),
                view.failReason(),
                view.createdAt(),
                view.finishedAt());
    }

    @GetMapping("/refunds")
    @Operation(summary = "查询退款单（keyset 分页）")
    public OpsQueryService.Page<OpsQueryService.RefundAdminView> refunds(
            @RequestParam(required = false) String orderNo,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long beforeId,
            @RequestParam(required = false) Integer limit) {
        return queryService.refunds(orderNo, status, beforeId, limit);
    }

    public record OpsRefundRequest(
            @NotBlank @Size(max = 255) String reason,
            @jakarta.validation.constraints.Min(1) Long amountFen) {}

    /** OPS-NEW-3: admin-owned refund view so the web layer never returns a domain record. */
    public record OpsRefundView(
            String refundNo,
            String orderNo,
            long amountFen,
            String status,
            String failReason,
            java.time.Instant createdAt,
            java.time.Instant finishedAt) {}
}
