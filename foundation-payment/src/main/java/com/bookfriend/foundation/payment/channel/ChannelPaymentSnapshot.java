package com.bookfriend.foundation.payment.channel;

import java.time.LocalDateTime;

public record ChannelPaymentSnapshot(
        long id,
        String channelPaymentNo,
        String merchantPaymentNo,
        long amountCents,
        String status,
        String externalTxnId,
        LocalDateTime paidAt,
        String failReason,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
