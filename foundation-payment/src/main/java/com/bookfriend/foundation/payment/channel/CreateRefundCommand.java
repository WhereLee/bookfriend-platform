package com.bookfriend.foundation.payment.channel;

public record CreateRefundCommand(
        String merchantRefundNo,
        String channelPaymentNo,
        long amountCents,
        String reason) {
}
