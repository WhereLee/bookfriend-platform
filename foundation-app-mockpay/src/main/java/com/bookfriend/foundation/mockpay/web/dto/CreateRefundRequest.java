package com.bookfriend.foundation.mockpay.web.dto;

public record CreateRefundRequest(
        String merchantRefundNo,
        String channelPaymentNo,
        Long amountCents,
        String reason) {
}
