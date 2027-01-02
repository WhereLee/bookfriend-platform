package com.bookfriend.gateway.reconciliation.model;

/** Open reconciliation item count grouped by kind (ops overview projection). */
public class ReconKindCountRow {

    private String kind;
    private long count;

    public String getKind() {
        return kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public long getCount() {
        return count;
    }

    public void setCount(long count) {
        this.count = count;
    }
}
