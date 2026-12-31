package com.bookfriend.gateway.reconciliation.model;

/** Projection of a hold that is still HELD after its expiry within the reconciled business day. */
public class StuckHoldRow {

    private String requestId;
    private long userId;
    private long heldMicros;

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

    public long getHeldMicros() {
        return heldMicros;
    }

    public void setHeldMicros(long heldMicros) {
        this.heldMicros = heldMicros;
    }
}
