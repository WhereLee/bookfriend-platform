package com.bookfriend.gateway.billing.model;

import java.time.Instant;

/** Row model for {@code plans} (subscription product with per-plan rate limits). */
public class PlanRow {

    private Long id;
    private String code;
    private String name;
    private long priceCents;
    private int periodDays;
    private long includedMicros;
    private int maxConcurrency;
    private int rpmLimit;
    private int tpmLimit;
    private String allowedModelsJson;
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

    public int getPeriodDays() {
        return periodDays;
    }

    public void setPeriodDays(int periodDays) {
        this.periodDays = periodDays;
    }

    public long getIncludedMicros() {
        return includedMicros;
    }

    public void setIncludedMicros(long includedMicros) {
        this.includedMicros = includedMicros;
    }

    public int getMaxConcurrency() {
        return maxConcurrency;
    }

    public void setMaxConcurrency(int maxConcurrency) {
        this.maxConcurrency = maxConcurrency;
    }

    public int getRpmLimit() {
        return rpmLimit;
    }

    public void setRpmLimit(int rpmLimit) {
        this.rpmLimit = rpmLimit;
    }

    public int getTpmLimit() {
        return tpmLimit;
    }

    public void setTpmLimit(int tpmLimit) {
        this.tpmLimit = tpmLimit;
    }

    public String getAllowedModelsJson() {
        return allowedModelsJson;
    }

    public void setAllowedModelsJson(String allowedModelsJson) {
        this.allowedModelsJson = allowedModelsJson;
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
