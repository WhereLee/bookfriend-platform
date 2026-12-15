package com.bookfriend.foundation.payment.domain;

import java.time.LocalDateTime;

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
        String requestHash) {
}
