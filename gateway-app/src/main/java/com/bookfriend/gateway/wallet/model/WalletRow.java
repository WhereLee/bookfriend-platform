package com.bookfriend.gateway.wallet.model;

import com.bookfriend.gateway.common.money.Micros;
import java.time.Instant;

/** Row model for {@code wallets} (two credit buckets: subscription + pack). */
public class WalletRow {

    private long userId;
    private Micros subBalanceMicros = Micros.ZERO;
    private Micros subHeldMicros = Micros.ZERO;
    private Micros packBalanceMicros = Micros.ZERO;
    private Micros packHeldMicros = Micros.ZERO;
    private long version;
    private Instant updatedAt;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public Micros getSubBalanceMicros() {
        return subBalanceMicros;
    }

    public void setSubBalanceMicros(Micros subBalanceMicros) {
        this.subBalanceMicros = subBalanceMicros;
    }

    public Micros getSubHeldMicros() {
        return subHeldMicros;
    }

    public void setSubHeldMicros(Micros subHeldMicros) {
        this.subHeldMicros = subHeldMicros;
    }

    public Micros getPackBalanceMicros() {
        return packBalanceMicros;
    }

    public void setPackBalanceMicros(Micros packBalanceMicros) {
        this.packBalanceMicros = packBalanceMicros;
    }

    public Micros getPackHeldMicros() {
        return packHeldMicros;
    }

    public void setPackHeldMicros(Micros packHeldMicros) {
        this.packHeldMicros = packHeldMicros;
    }

    public long getVersion() {
        return version;
    }

    public void setVersion(long version) {
        this.version = version;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
