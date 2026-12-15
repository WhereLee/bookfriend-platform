package com.bookfriend.foundation.payment.domain;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.AutomapConstructor;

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
        String reason,
        byte[] rawPayload,
        boolean verified,
        Long signatureTimestamp,
        String signatureNonce,
        String status,
        int attemptCount,
        LocalDateTime nextAttemptAt,
        LocalDateTime lockedUntil,
        String leaseOwner,
        String lastError,
        LocalDateTime processedAt,
        LocalDateTime updatedAt) {

    @AutomapConstructor
    public PaymentCallbackRecord(
            long id,
            String paymentNo,
            String externalTxnId,
            String payloadSha256,
            String signature,
            LocalDateTime receivedAt,
            boolean applied,
            Long amountCents,
            String callbackStatus,
            String reason,
            byte[] rawPayload,
            boolean verified,
            Long signatureTimestamp,
            String signatureNonce,
            String status,
            int attemptCount,
            LocalDateTime nextAttemptAt,
            LocalDateTime lockedUntil,
            String leaseOwner,
            String lastError,
            LocalDateTime processedAt,
            LocalDateTime updatedAt) {
        this.id = id;
        this.paymentNo = paymentNo;
        this.externalTxnId = externalTxnId;
        this.payloadSha256 = payloadSha256;
        this.signature = signature;
        this.receivedAt = receivedAt;
        this.applied = applied;
        this.amountCents = amountCents;
        this.callbackStatus = callbackStatus;
        this.reason = reason;
        this.rawPayload = rawPayload;
        this.verified = verified;
        this.signatureTimestamp = signatureTimestamp;
        this.signatureNonce = signatureNonce;
        this.status = status;
        this.attemptCount = attemptCount;
        this.nextAttemptAt = nextAttemptAt;
        this.lockedUntil = lockedUntil;
        this.leaseOwner = leaseOwner;
        this.lastError = lastError;
        this.processedAt = processedAt;
        this.updatedAt = updatedAt;
    }

    public PaymentCallbackRecord(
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
        this(id, paymentNo, externalTxnId, payloadSha256, signature, receivedAt, applied,
                amountCents, callbackStatus, reason, null, false, null, null, null, 0, null,
                null, null, null, null, null);
    }
}
