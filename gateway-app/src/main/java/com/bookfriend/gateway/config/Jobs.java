package com.bookfriend.gateway.config;

import jakarta.validation.constraints.Min;

public class Jobs {
    private boolean outboxRelayEnabled = true;
    private boolean holdSweepEnabled = true;
    private boolean subscriptionRenewalEnabled = true;

    @Min(1000)
    private long subscriptionRenewalIntervalMs = 300000;

    private boolean paymentRepairEnabled = true;

    @Min(1000)
    private long paymentRepairIntervalMs = 30000;

    private boolean paymentCloseEnabled = true;

    @Min(1000)
    private long paymentCloseIntervalMs = 60000;

    @Min(1000)
    private long holdSweepIntervalMs = 30000;

    @Min(1)
    private int holdSweepBatchSize = 100;

    private boolean reconciliationEnabled = true;

    @Min(1000)
    private long reconciliationIntervalMs = 300000;

    private boolean supportSlaEnabled = true;

    @Min(1000)
    private long supportSlaIntervalMs = 60000;

    public boolean isOutboxRelayEnabled() {
        return outboxRelayEnabled;
    }

    public void setOutboxRelayEnabled(boolean outboxRelayEnabled) {
        this.outboxRelayEnabled = outboxRelayEnabled;
    }

    public boolean isReconciliationEnabled() {
        return reconciliationEnabled;
    }

    public void setReconciliationEnabled(boolean reconciliationEnabled) {
        this.reconciliationEnabled = reconciliationEnabled;
    }

    public long getReconciliationIntervalMs() {
        return reconciliationIntervalMs;
    }

    public void setReconciliationIntervalMs(long reconciliationIntervalMs) {
        this.reconciliationIntervalMs = reconciliationIntervalMs;
    }

    public boolean isPaymentRepairEnabled() {
        return paymentRepairEnabled;
    }

    public void setPaymentRepairEnabled(boolean paymentRepairEnabled) {
        this.paymentRepairEnabled = paymentRepairEnabled;
    }

    public long getPaymentRepairIntervalMs() {
        return paymentRepairIntervalMs;
    }

    public void setPaymentRepairIntervalMs(long paymentRepairIntervalMs) {
        this.paymentRepairIntervalMs = paymentRepairIntervalMs;
    }

    public boolean isPaymentCloseEnabled() {
        return paymentCloseEnabled;
    }

    public void setPaymentCloseEnabled(boolean paymentCloseEnabled) {
        this.paymentCloseEnabled = paymentCloseEnabled;
    }

    public long getPaymentCloseIntervalMs() {
        return paymentCloseIntervalMs;
    }

    public void setPaymentCloseIntervalMs(long paymentCloseIntervalMs) {
        this.paymentCloseIntervalMs = paymentCloseIntervalMs;
    }

    public boolean isHoldSweepEnabled() {
        return holdSweepEnabled;
    }

    public void setHoldSweepEnabled(boolean holdSweepEnabled) {
        this.holdSweepEnabled = holdSweepEnabled;
    }

    public boolean isSubscriptionRenewalEnabled() {
        return subscriptionRenewalEnabled;
    }

    public void setSubscriptionRenewalEnabled(boolean subscriptionRenewalEnabled) {
        this.subscriptionRenewalEnabled = subscriptionRenewalEnabled;
    }

    public long getSubscriptionRenewalIntervalMs() {
        return subscriptionRenewalIntervalMs;
    }

    public void setSubscriptionRenewalIntervalMs(long subscriptionRenewalIntervalMs) {
        this.subscriptionRenewalIntervalMs = subscriptionRenewalIntervalMs;
    }

    public long getHoldSweepIntervalMs() {
        return holdSweepIntervalMs;
    }

    public void setHoldSweepIntervalMs(long holdSweepIntervalMs) {
        this.holdSweepIntervalMs = holdSweepIntervalMs;
    }

    public int getHoldSweepBatchSize() {
        return holdSweepBatchSize;
    }

    public void setHoldSweepBatchSize(int holdSweepBatchSize) {
        this.holdSweepBatchSize = holdSweepBatchSize;
    }

    public boolean isSupportSlaEnabled() {
        return supportSlaEnabled;
    }

    public void setSupportSlaEnabled(boolean supportSlaEnabled) {
        this.supportSlaEnabled = supportSlaEnabled;
    }

    public long getSupportSlaIntervalMs() {
        return supportSlaIntervalMs;
    }

    public void setSupportSlaIntervalMs(long supportSlaIntervalMs) {
        this.supportSlaIntervalMs = supportSlaIntervalMs;
    }
}
