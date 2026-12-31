package com.bookfriend.gateway.admin.model;

/** Grouped count projection (e.g. open reconciliation items per kind). */
public class KindCountRow {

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
