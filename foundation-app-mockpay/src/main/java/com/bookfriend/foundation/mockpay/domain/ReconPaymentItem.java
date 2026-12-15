package com.bookfriend.foundation.mockpay.domain;

import java.time.LocalDateTime;

public record ReconPaymentItem(
        long id,
        String channelPaymentNo,
        String merchantPaymentNo,
        long amountCents,
        String status,
        String externalTxnId,
        LocalDateTime paidAt,
        String failReason,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
}
