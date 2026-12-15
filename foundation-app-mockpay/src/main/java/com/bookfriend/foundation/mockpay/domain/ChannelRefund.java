package com.bookfriend.foundation.mockpay.domain;

import java.time.LocalDateTime;

public record ChannelRefund(
        long id,
        String channelRefundNo,
        String merchantRefundNo,
        String channelPaymentNo,
        long amountCents,
        String reason,
        ChannelRefundStatus status,
        String failReason,
        LocalDateTime autoCompleteAt,
        LocalDateTime completedAt,
        int version,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
