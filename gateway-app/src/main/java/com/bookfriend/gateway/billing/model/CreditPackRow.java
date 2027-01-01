package com.bookfriend.gateway.billing.model;

import java.time.Instant;

/** Row model for {@code credit_packs} (one-off credit pack product). */
public class CreditPackRow {

    private Long id;
    private String code;
    private String name;
    private long priceCents;
    private long includedMicros;
    private String status;
    private int version;
    private Instant createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public long getPriceCents() {
        return priceCents;
    }

    public void setPriceCents(long priceCents) {
        this.priceCents = priceCents;
    }

    public long getIncludedMicros() {
        return includedMicros;
    }

    public void setIncludedMicros(long includedMicros) {
        this.includedMicros = includedMicros;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public int getVersion() {
        return version;
    }

    public void setVersion(int version) {
        this.version = version;
    }
}
