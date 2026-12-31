package com.bookfriend.gateway.auth.model;

import java.time.Instant;

/** Row model for {@code device_codes} (RFC 8628-style device pairing). */
public class DeviceCodeRow {

    private Long id;
    private String deviceCodeHash;
    private String userCode;
    private String clientName;
    private String status;
    private Long userId;
    private int intervalS;
    private Instant lastPolledAt;
    private Instant expiresAt;
    private Instant consumedAt;
    private Instant createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getDeviceCodeHash() {
        return deviceCodeHash;
    }

    public void setDeviceCodeHash(String deviceCodeHash) {
        this.deviceCodeHash = deviceCodeHash;
    }

    public String getUserCode() {
        return userCode;
    }

    public void setUserCode(String userCode) {
        this.userCode = userCode;
    }

    public String getClientName() {
        return clientName;
    }

    public void setClientName(String clientName) {
        this.clientName = clientName;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public int getIntervalS() {
        return intervalS;
    }

    public void setIntervalS(int intervalS) {
        this.intervalS = intervalS;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public Instant getConsumedAt() {
        return consumedAt;
    }

    public void setConsumedAt(Instant consumedAt) {
        this.consumedAt = consumedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getLastPolledAt() {
        return lastPolledAt;
    }

    public void setLastPolledAt(Instant lastPolledAt) {
        this.lastPolledAt = lastPolledAt;
    }
}
