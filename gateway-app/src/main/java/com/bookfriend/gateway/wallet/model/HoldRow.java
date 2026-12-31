package com.bookfriend.gateway.wallet.model;

import com.bookfriend.gateway.common.money.Micros;
import java.time.Instant;

/** Row model for {@code holds}: funds frozen at admission, closed by settle / release / expiry. */
public class HoldRow {

    private Long id;
    private String requestId;
    private long userId;
    private Micros subHoldMicros = Micros.ZERO;
    private Micros packHoldMicros = Micros.ZERO;
    private String status;
    private Instant expiresAt;
    private Instant createdAt;
    private Instant closedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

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

    public Micros getSubHoldMicros() {
        return subHoldMicros;
    }

    public void setSubHoldMicros(Micros subHoldMicros) {
        this.subHoldMicros = subHoldMicros;
    }

    public Micros getPackHoldMicros() {
        return packHoldMicros;
    }

    public void setPackHoldMicros(Micros packHoldMicros) {
        this.packHoldMicros = packHoldMicros;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getClosedAt() {
        return closedAt;
    }

    public void setClosedAt(Instant closedAt) {
        this.closedAt = closedAt;
    }
}
