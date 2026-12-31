package com.bookfriend.gateway.billing.model;

import java.time.Instant;

/** Row model for {@code credit_grants}, including refund audit columns. */
public class CreditGrantRow {

    private Long id;
    private long userId;
    private String source;
    private String bucket;
    private long amountMicros;
    private long remainingMicros;
    private String idempotencyKey;
    private Long paymentOrderId;
    private Instant refundedAt;
    private String refundNo;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public String getBucket() {
        return bucket;
    }

    public void setBucket(String bucket) {
        this.bucket = bucket;
    }

    public long getAmountMicros() {
        return amountMicros;
    }

    public void setAmountMicros(long amountMicros) {
        this.amountMicros = amountMicros;
    }

    public long getRemainingMicros() {
        return remainingMicros;
    }

    public void setRemainingMicros(long remainingMicros) {
        this.remainingMicros = remainingMicros;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public Long getPaymentOrderId() {
        return paymentOrderId;
    }

    public void setPaymentOrderId(Long paymentOrderId) {
        this.paymentOrderId = paymentOrderId;
    }

    public Instant getRefundedAt() {
        return refundedAt;
    }

    public void setRefundedAt(Instant refundedAt) {
        this.refundedAt = refundedAt;
    }

    public String getRefundNo() {
        return refundNo;
    }

    public void setRefundNo(String refundNo) {
        this.refundNo = refundNo;
    }
}
