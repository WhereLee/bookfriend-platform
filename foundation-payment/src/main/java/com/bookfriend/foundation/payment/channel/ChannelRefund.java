package com.bookfriend.foundation.payment.channel;

import java.time.LocalDateTime;

public record ChannelRefund(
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
