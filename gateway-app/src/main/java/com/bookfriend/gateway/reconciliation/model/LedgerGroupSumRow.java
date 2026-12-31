package com.bookfriend.gateway.reconciliation.model;

/** Projection of a ledger entry group whose entries do not sum to zero. */
public class LedgerGroupSumRow {

    private String entryGroup;
    private long totalMicros;

    public String getEntryGroup() {
        return entryGroup;
    }

    public void setEntryGroup(String entryGroup) {
        this.entryGroup = entryGroup;
    }

    public long getTotalMicros() {
        return totalMicros;
    }

    public void setTotalMicros(long totalMicros) {
        this.totalMicros = totalMicros;
    }
}
