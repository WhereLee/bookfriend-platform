package com.bookfriend.gateway.payment.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.port.OpsScopeGuard;
import org.springframework.stereotype.Service;

/** Ops-initiated refund wrapper: required reason and mandatory audit around the shared refund flow. */
@Service
public class OpsRefundService {

    private static final int KEY_MAX = 128;
    private static final int REASON_MAX = 255;

    private final RefundService refundService;
    private final OpsScopeGuard opsScope;

    public OpsRefundService(RefundService refundService, OpsScopeGuard opsScope) {
        this.refundService = refundService;
        this.opsScope = opsScope;
    }

    @AuditLog(action = "REFUND_APPLY_OPS", targetType = "PAYMENT_ORDER", targetId = "#p1")
    public RefundService.RefundView applyRefund(
            long operatorId, String orderNo, Long amountFen, String reason, String idempotencyKey) {
        opsScope.requireAny("FINANCE", "ADMIN");
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > KEY_MAX) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "缺少或非法的 Idempotency-Key 请求头");
        }
        String cleanReason = reason == null ? "" : reason.trim();
        if (cleanReason.isEmpty() || cleanReason.length() > REASON_MAX) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "退款原因必填且不超过 " + REASON_MAX + " 字");
        }
        return refundService.applyByOps(operatorId, orderNo, amountFen, cleanReason, idempotencyKey);
    }
}
