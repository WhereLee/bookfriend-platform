package com.bookfriend.gateway.metering.model;

import java.time.Instant;

/** Row model for {@code pricing_rules} (append-only versions; unit prices are micros per million tokens). */
public class PricingRuleRow {

    private Long id;
    private String model;
    private long inputPriceMicrosPerMillion;
    private long outputPriceMicrosPerMillion;
    private Instant effectiveFrom;
    private Long createdBy;
    private Instant createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public long getInputPriceMicrosPerMillion() {
        return inputPriceMicrosPerMillion;
    }

    public void setInputPriceMicrosPerMillion(long inputPriceMicrosPerMillion) {
        this.inputPriceMicrosPerMillion = inputPriceMicrosPerMillion;
    }

    public long getOutputPriceMicrosPerMillion() {
        return outputPriceMicrosPerMillion;
    }

    public void setOutputPriceMicrosPerMillion(long outputPriceMicrosPerMillion) {
        this.outputPriceMicrosPerMillion = outputPriceMicrosPerMillion;
    }

    public Instant getEffectiveFrom() {
        return effectiveFrom;
    }

    public void setEffectiveFrom(Instant effectiveFrom) {
        this.effectiveFrom = effectiveFrom;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(Long createdBy) {
        this.createdBy = createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
