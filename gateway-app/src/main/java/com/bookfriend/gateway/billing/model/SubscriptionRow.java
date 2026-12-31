package com.bookfriend.gateway.billing.model;

import java.time.Instant;

/** Row model for {@code subscriptions}. */
public class SubscriptionRow {

    private Long id;
    private long userId;
    private long planId;
    private String status;
    private Instant periodStart;
    private Instant periodEnd;
    private boolean autoRenew;
    private String autoDebitAgreementNo;
    private Instant graceUntil;
    private int renewalFailures;
    private Instant renewalLastAttemptAt;
    private Instant cancelRequestedAt;
    private Instant agreementCancelledAt;
    private int agreementCancelAttempts;
    private Instant agreementCancelLastAttemptAt;
    private Long pendingPlanId;
    private Instant pendingPlanRequestedAt;
    private Instant createdAt;
    private Instant updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public long getPlanId() {
        return planId;
    }

    public void setPlanId(long planId) {
        this.planId = planId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Instant getPeriodStart() {
        return periodStart;
    }

    public void setPeriodStart(Instant periodStart) {
        this.periodStart = periodStart;
    }

    public Instant getPeriodEnd() {
        return periodEnd;
    }

    public void setPeriodEnd(Instant periodEnd) {
        this.periodEnd = periodEnd;
    }

    public boolean isAutoRenew() {
        return autoRenew;
    }

    public void setAutoRenew(boolean autoRenew) {
        this.autoRenew = autoRenew;
    }

    public String getAutoDebitAgreementNo() {
        return autoDebitAgreementNo;
    }

    public void setAutoDebitAgreementNo(String autoDebitAgreementNo) {
        this.autoDebitAgreementNo = autoDebitAgreementNo;
    }

    public Instant getGraceUntil() {
        return graceUntil;
    }

    public void setGraceUntil(Instant graceUntil) {
        this.graceUntil = graceUntil;
    }

    public int getRenewalFailures() {
        return renewalFailures;
    }

    public void setRenewalFailures(int renewalFailures) {
        this.renewalFailures = renewalFailures;
    }

    public Instant getRenewalLastAttemptAt() {
        return renewalLastAttemptAt;
    }

    public void setRenewalLastAttemptAt(Instant renewalLastAttemptAt) {
        this.renewalLastAttemptAt = renewalLastAttemptAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public Instant getCancelRequestedAt() {
        return cancelRequestedAt;
    }

    public void setCancelRequestedAt(Instant cancelRequestedAt) {
        this.cancelRequestedAt = cancelRequestedAt;
    }

    public Instant getAgreementCancelledAt() {
        return agreementCancelledAt;
    }

    public void setAgreementCancelledAt(Instant agreementCancelledAt) {
        this.agreementCancelledAt = agreementCancelledAt;
    }

    public int getAgreementCancelAttempts() {
        return agreementCancelAttempts;
    }

    public void setAgreementCancelAttempts(int agreementCancelAttempts) {
        this.agreementCancelAttempts = agreementCancelAttempts;
    }

    public Instant getAgreementCancelLastAttemptAt() {
        return agreementCancelLastAttemptAt;
    }

    public void setAgreementCancelLastAttemptAt(Instant agreementCancelLastAttemptAt) {
        this.agreementCancelLastAttemptAt = agreementCancelLastAttemptAt;
    }

    public Long getPendingPlanId() {
        return pendingPlanId;
    }

    public void setPendingPlanId(Long pendingPlanId) {
        this.pendingPlanId = pendingPlanId;
    }

    public Instant getPendingPlanRequestedAt() {
        return pendingPlanRequestedAt;
    }

    public void setPendingPlanRequestedAt(Instant pendingPlanRequestedAt) {
        this.pendingPlanRequestedAt = pendingPlanRequestedAt;
    }
}
