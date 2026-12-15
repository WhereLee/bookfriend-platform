package com.bookfriend.foundation.mockpay.web.dto;

import java.time.LocalDateTime;

public record CreatePaymentRequest(
        String merchantPaymentNo,
        Long amountCents,
        String subject,
        LocalDateTime expireAt,
        String notifyUrl) {
}
