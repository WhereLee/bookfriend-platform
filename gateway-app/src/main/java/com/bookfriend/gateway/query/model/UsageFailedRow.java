package com.bookfriend.gateway.query.model;

/** Failed-request accounting: whether failed requests were charged (estimated) or released. */
public class UsageFailedRow {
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
