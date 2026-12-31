package com.bookfriend.gateway.wallet.model;

/** Append-only double-entry ledger row ({@code ledger_entries}); never updated or deleted. */
public class LedgerEntryRow {

    private Long id;
    private String entryGroup;
    private long accountId;
    private long amountMicros;
    private String entryType;
    private String requestId;
    private Long grantId;
    private Long paymentOrderId;
    private String refundNo;
    private String note;
    private java.time.Instant createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getEntryGroup() {
        return entryGroup;
    }

    public void setEntryGroup(String entryGroup) {
        this.entryGroup = entryGroup;
    }

    public long getAccountId() {
        return accountId;
    }

    public void setAccountId(long accountId) {
        this.accountId = accountId;
    }

    public long getAmountMicros() {
        return amountMicros;
    }

    public void setAmountMicros(long amountMicros) {
        this.amountMicros = amountMicros;
    }

    public String getEntryType() {
        return entryType;
    }

    public void setEntryType(String entryType) {
        this.entryType = entryType;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public Long getGrantId() {
        return grantId;
    }

    public void setGrantId(Long grantId) {
        this.grantId = grantId;
    }

    public Long getPaymentOrderId() {
        return paymentOrderId;
    }

    public void setPaymentOrderId(Long paymentOrderId) {
        this.paymentOrderId = paymentOrderId;
    }

    public String getRefundNo() {
        return refundNo;
    }

    public void setRefundNo(String refundNo) {
        this.refundNo = refundNo;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public java.time.Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(java.time.Instant createdAt) {
        this.createdAt = createdAt;
    }
}
