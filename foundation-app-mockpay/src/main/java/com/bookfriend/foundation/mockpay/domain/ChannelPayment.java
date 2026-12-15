package com.bookfriend.foundation.mockpay.domain;

import java.time.LocalDateTime;

public record ChannelPayment(
        long id,
        String channelPaymentNo,
        String merchantPaymentNo,
        long amountCents,
        String subject,
        ChannelPaymentStatus status,
        String payUrl,
        LocalDateTime expireAt,
        String notifyUrl,
        String externalTxnId,
        LocalDateTime paidAt,
        String failReason,
        int version,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
