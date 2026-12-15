package com.bookfriend.foundation.core.recon;

import java.time.LocalDateTime;

public record MockPayReconCoreRefund(
        String refundNo,
        long amountCents,
        String status,
        String channelRefundNo,
        String channelStatus,
        LocalDateTime createdAt) {
}
