package com.bookfriend.foundation.payment.domain;

import java.time.LocalDateTime;

public record Payment(
        long id,
        String paymentNo,
        long orderId,
        long userId,
        long amountCents,
        long refundedCents,
        String channel,
        PaymentStatus status,
        String externalTxnId,
        String idempotencyKey,
        LocalDateTime succeededAt,
        String failedReason,
        int version,
        LocalDateTime createdAt,
        String requestHash) {
}
