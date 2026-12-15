package com.bookfriend.foundation.core.recon;

import java.time.LocalDateTime;

public record MockPayReconCoreCallback(
        long id,
        String paymentNo,
        String externalTxnId,
        String payloadSha256,
        String status,
        int attemptCount,
        String lastError,
        boolean verified,
        LocalDateTime receivedAt) {
}
