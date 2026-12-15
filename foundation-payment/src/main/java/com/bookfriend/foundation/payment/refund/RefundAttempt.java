package com.bookfriend.foundation.payment.refund;

import java.time.LocalDateTime;

public record RefundAttempt(
        long id,
        String refundNo,
        int attemptNo,
        String requestNo,
        String operation,
        String result,
        String errorMessage,
        long durationMs,
        String responseSummary,
        LocalDateTime createdAt) {
}
