package com.bookfriend.foundation.core.recon;

import java.time.LocalDateTime;

public record MockPayReconCorePayment(
        String paymentNo,
        long amountCents,
        String status,
        String externalTxnId,
        String channelPaymentNo,
        String channelStatus,
        LocalDateTime createdAt) {
}
