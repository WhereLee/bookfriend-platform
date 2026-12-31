package com.bookfriend.gateway.reconciliation.model;

/** Projection comparing one wallet row with its ledger account sums and open-hold sums. */
public class WalletCheckRow {

    private long userId;
    private long subBalanceMicros;
    private long subHeldMicros;
    private long packBalanceMicros;
    private long packHeldMicros;
    private long subLedger;
    private long packLedger;
    private long subOpenHeld;
    private long packOpenHeld;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public long getSubBalanceMicros() {
        return subBalanceMicros;
    }

    public void setSubBalanceMicros(long subBalanceMicros) {
        this.subBalanceMicros = subBalanceMicros;
    }

    public long getSubHeldMicros() {
        return subHeldMicros;
    }

    public void setSubHeldMicros(long subHeldMicros) {
        this.subHeldMicros = subHeldMicros;
    }

    public long getPackBalanceMicros() {
        return packBalanceMicros;
    }

    public void setPackBalanceMicros(long packBalanceMicros) {
        this.packBalanceMicros = packBalanceMicros;
    }

    public long getPackHeldMicros() {
        return packHeldMicros;
    }

    public void setPackHeldMicros(long packHeldMicros) {
        this.packHeldMicros = packHeldMicros;
    }

    public long getSubLedger() {
        return subLedger;
    }

    public void setSubLedger(long subLedger) {
        this.subLedger = subLedger;
    }

    public long getPackLedger() {
        return packLedger;
    }

    public void setPackLedger(long packLedger) {
        this.packLedger = packLedger;
    }

    public long getSubOpenHeld() {
        return subOpenHeld;
    }

    public void setSubOpenHeld(long subOpenHeld) {
        this.subOpenHeld = subOpenHeld;
    }

    public long getPackOpenHeld() {
        return packOpenHeld;
    }

    public void setPackOpenHeld(long packOpenHeld) {
        this.packOpenHeld = packOpenHeld;
    }
}
