package com.bookfriend.foundation.payment.channel;

import java.time.LocalDateTime;

public record CreatePaymentCommand(
        String merchantPaymentNo,
        long amountCents,
        String subject,
        LocalDateTime expireAt,
        String notifyUrl) {
}
