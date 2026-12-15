package com.bookfriend.foundation.mockpay.domain;

import java.time.LocalDateTime;

public record ReconCallbackItem(
        long id,
        String eventId,
        String eventType,
        String paymentNo,
        String externalTxnId,
        String payloadSha256,
        String status,
        int attemptCount,
        LocalDateTime deliveredAt,
        LocalDateTime createdAt) {
}
