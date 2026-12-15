package com.bookfriend.foundation.payment.domain;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.AutomapConstructor;

public record Refund(
        long id,
        String refundNo,
        long userId,
        long orderId,
        long paymentId,
        long amountCents,
        String reason,
        RefundStatus status,
        String idempotencyKey,
        LocalDateTime succeededAt,
        String failedReason,
        LocalDateTime createdAt,
        String requestHash,
        String channelRefundNo,
        String channelStatus,
        int attemptCount,
        LocalDateTime nextQueryAt,
        LocalDateTime lockedUntil,
        String leaseOwner,
        String lastError,
        LocalDateTime channelRequestedAt,
        LocalDateTime channelCompletedAt) {

    @AutomapConstructor
    public Refund {
    }

    public Refund(long id, String refundNo, long userId, long orderId, long paymentId,
                  long amountCents, String reason, RefundStatus status, String idempotencyKey,
                  LocalDateTime succeededAt, String failedReason, LocalDateTime createdAt,
                  String requestHash) {
        this(id, refundNo, userId, orderId, paymentId, amountCents, reason, status, idempotencyKey,
                succeededAt, failedReason, createdAt, requestHash, null, null, 0, null, null, null,
                null, null, null);
    }
}
