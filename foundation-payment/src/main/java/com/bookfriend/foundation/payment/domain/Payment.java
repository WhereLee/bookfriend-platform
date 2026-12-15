package com.bookfriend.foundation.payment.domain;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.AutomapConstructor;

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
        String requestHash,
        String channelPaymentNo,
        String channelPayUrl,
        LocalDateTime channelExpireAt,
        String channelStatus,
        LocalDateTime lastChannelSyncAt) {

    @AutomapConstructor
    public Payment {
    }

    public Payment(long id, String paymentNo, long orderId, long userId, long amountCents,
                   long refundedCents, String channel, PaymentStatus status, String externalTxnId,
                   String idempotencyKey, LocalDateTime succeededAt, String failedReason,
                   int version, LocalDateTime createdAt, String requestHash) {
        this(id, paymentNo, orderId, userId, amountCents, refundedCents, channel, status,
                externalTxnId, idempotencyKey, succeededAt, failedReason, version, createdAt,
                requestHash, null, null, null, null, null);
    }
}
