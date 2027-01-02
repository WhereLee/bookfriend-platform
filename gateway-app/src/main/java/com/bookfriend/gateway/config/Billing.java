package com.bookfriend.gateway.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public class Billing {
    @Min(60)
    private int holdTtlSeconds = 960;

    @Min(0)
    private long maxHoldMicros = 100_000_000L;

    @Valid
    @NotNull
    private final Renewal renewal = new Renewal();

    public Renewal getRenewal() {
        return renewal;
    }

    public int getHoldTtlSeconds() {
        return holdTtlSeconds;
    }

    public void setHoldTtlSeconds(int holdTtlSeconds) {
        this.holdTtlSeconds = holdTtlSeconds;
    }

    public long getMaxHoldMicros() {
        return maxHoldMicros;
    }

    public void setMaxHoldMicros(long maxHoldMicros) {
        this.maxHoldMicros = maxHoldMicros;
    }
}
