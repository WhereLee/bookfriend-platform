package com.bookfriend.foundation.payment.callback;

public record PaymentCallbackInboxEntry(
        String paymentNo,
        String externalTxnId,
        long amountCents,
        String callbackStatus,
        String reason,
        byte[] rawPayload,
        String signature,
        long signatureTimestamp,
        String signatureNonce,
        String payloadSha256) {
}
