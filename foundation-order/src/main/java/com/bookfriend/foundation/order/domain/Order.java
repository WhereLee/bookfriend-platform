package com.bookfriend.foundation.order.domain;

import java.time.LocalDateTime;

public record Order(
        long id,
        String orderNo,
        long userId,
        long productId,
        String productSnapshotJson,
        int quantity,
        long amountCents,
        OrderStatus status,
        String idempotencyKey,
        LocalDateTime paidAt,
        LocalDateTime fulfilledAt,
        LocalDateTime closedAt,
        LocalDateTime refundedAt,
        int version,
        LocalDateTime createdAt,
        LocalDateTime expiresAt,
        String requestHash) {
}
