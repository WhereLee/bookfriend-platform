package com.bookfriend.foundation.payment.domain;

import java.time.LocalDateTime;

public record PaymentCallbackRecord(
        long id,
        String paymentNo,
        String externalTxnId,
        String payloadSha256,
        String signature,
        LocalDateTime receivedAt,
        boolean applied,
        Long amountCents,
        String callbackStatus,
        String reason) {
}
