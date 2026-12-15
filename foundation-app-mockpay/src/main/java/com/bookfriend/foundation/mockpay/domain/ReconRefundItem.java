package com.bookfriend.foundation.mockpay.domain;

import java.time.LocalDateTime;

public record ReconRefundItem(
        long id,
        String channelRefundNo,
        String merchantRefundNo,
        String channelPaymentNo,
        long amountCents,
        String status,
        String failReason,
        LocalDateTime completedAt,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
