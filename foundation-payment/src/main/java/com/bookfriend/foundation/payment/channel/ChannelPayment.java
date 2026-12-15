package com.bookfriend.foundation.payment.channel;

import java.time.LocalDateTime;

public record ChannelPayment(
        String channelPaymentNo,
        String merchantPaymentNo,
        long amountCents,
        String status,
        String payUrl,
        LocalDateTime expireAt,
        String externalTxnId,
        LocalDateTime paidAt,
        String failReason,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
