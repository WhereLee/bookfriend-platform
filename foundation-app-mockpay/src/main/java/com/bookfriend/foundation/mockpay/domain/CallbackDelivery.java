package com.bookfriend.foundation.mockpay.domain;

import java.time.LocalDateTime;

public record CallbackDelivery(
        long id,
        String eventId,
        CallbackEventType eventType,
        String merchantPaymentNo,
        String externalTxnId,
        String targetUrl,
        String payloadJson,
        String payloadSha256,
        String signature,
        CallbackDeliveryStatus status,
        int attemptCount,
        int maxAttempts,
        LocalDateTime nextAttemptAt,
        LocalDateTime lockedUntil,
        String leaseOwner,
        String lastError,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        LocalDateTime deliveredAt) {
}
