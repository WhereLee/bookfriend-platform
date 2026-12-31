package com.bookfriend.gateway.gateway.model;

import java.time.Instant;

/** Reader-facing view row of {@code chat_requests} (no prompt/response content ever stored). */
public class ChatRequestViewRow {

    private Long id;
    private String requestId;
    private String model;
    private boolean stream;
    private String status;
    private String settleStatus;
    private Integer promptTokens;
    private Integer completionTokens;
    private Long costMicros;
    private String usageSource;
    private String errorCode;
    private Integer ttftMs;
    private Integer totalMs;
    private Instant createdAt;
    private Instant finishedAt;
    private Long holdMicros;
    private Long priceRuleId;
    private Long inputUnitPrice;
    private Long outputUnitPrice;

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

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public boolean isStream() {
        return stream;
    }

    public void setStream(boolean stream) {
        this.stream = stream;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getSettleStatus() {
        return settleStatus;
    }

    public void setSettleStatus(String settleStatus) {
        this.settleStatus = settleStatus;
    }

    public Integer getPromptTokens() {
        return promptTokens;
    }

    public void setPromptTokens(Integer promptTokens) {
        this.promptTokens = promptTokens;
    }

    public Integer getCompletionTokens() {
        return completionTokens;
    }

    public void setCompletionTokens(Integer completionTokens) {
        this.completionTokens = completionTokens;
    }

    public Long getCostMicros() {
        return costMicros;
    }

    public void setCostMicros(Long costMicros) {
        this.costMicros = costMicros;
    }

    public String getUsageSource() {
        return usageSource;
    }

    public void setUsageSource(String usageSource) {
        this.usageSource = usageSource;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public void setErrorCode(String errorCode) {
        this.errorCode = errorCode;
    }

    public Integer getTtftMs() {
        return ttftMs;
    }

    public void setTtftMs(Integer ttftMs) {
        this.ttftMs = ttftMs;
    }

    public Integer getTotalMs() {
        return totalMs;
    }

    public void setTotalMs(Integer totalMs) {
        this.totalMs = totalMs;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }

    public Long getHoldMicros() {
        return holdMicros;
    }

    public void setHoldMicros(Long holdMicros) {
        this.holdMicros = holdMicros;
    }

    public Long getPriceRuleId() {
        return priceRuleId;
    }

    public void setPriceRuleId(Long priceRuleId) {
        this.priceRuleId = priceRuleId;
    }

    public Long getInputUnitPrice() {
        return inputUnitPrice;
    }

    public void setInputUnitPrice(Long inputUnitPrice) {
        this.inputUnitPrice = inputUnitPrice;
    }

    public Long getOutputUnitPrice() {
        return outputUnitPrice;
    }

    public void setOutputUnitPrice(Long outputUnitPrice) {
        this.outputUnitPrice = outputUnitPrice;
    }
}
