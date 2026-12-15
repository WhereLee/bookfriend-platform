package com.bookfriend.foundation.payment.channel;

import java.time.LocalDateTime;

public record ChannelCallbackDeliverySnapshot(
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
