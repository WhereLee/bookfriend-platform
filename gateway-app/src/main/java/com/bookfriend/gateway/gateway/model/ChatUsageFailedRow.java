package com.bookfriend.gateway.gateway.model;

/** Failed-request accounting aggregate (counts and charged micros) over a reader's chat requests. */
public class ChatUsageFailedRow {

    private long failedCount;
    private long chargedCount;
    private long releasedCount;
    private long chargedMicros;

    public long getFailedCount() {
        return failedCount;
    }

    public void setFailedCount(long failedCount) {
        this.failedCount = failedCount;
    }

    public long getChargedCount() {
        return chargedCount;
    }

    public void setChargedCount(long chargedCount) {
        this.chargedCount = chargedCount;
    }

    public long getReleasedCount() {
        return releasedCount;
    }

    public void setReleasedCount(long releasedCount) {
        this.releasedCount = releasedCount;
    }

    public long getChargedMicros() {
        return chargedMicros;
    }

    public void setChargedMicros(long chargedMicros) {
        this.chargedMicros = chargedMicros;
    }
}
