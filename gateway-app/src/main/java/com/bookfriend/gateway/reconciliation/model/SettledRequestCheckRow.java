package com.bookfriend.gateway.reconciliation.model;

/** Projection of one SETTLED chat request joined with its hold status and consumption ledger sum. */
public class SettledRequestCheckRow {

    private String requestId;
    private long userId;
    private Long costMicros;
    private String holdStatus;
    private long ledgerMicros;

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public Long getCostMicros() {
        return costMicros;
    }

    public void setCostMicros(Long costMicros) {
        this.costMicros = costMicros;
    }

    public String getHoldStatus() {
        return holdStatus;
    }

    public void setHoldStatus(String holdStatus) {
        this.holdStatus = holdStatus;
    }

    public long getLedgerMicros() {
        return ledgerMicros;
    }

    public void setLedgerMicros(long ledgerMicros) {
        this.ledgerMicros = ledgerMicros;
    }
}
