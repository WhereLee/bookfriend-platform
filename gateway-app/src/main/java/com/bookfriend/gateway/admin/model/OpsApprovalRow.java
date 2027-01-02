package com.bookfriend.gateway.admin.model;

import java.time.Instant;

/** One four-eyes approval request for a sensitive ops action (currently WALLET_ADJUST). */
public class OpsApprovalRow {

    private Long id;
    private String kind;
    private long requesterId;
    private Long approverId;
    private long userId;
    private String bucket;
    private long deltaMicros;
    private String reason;
    private Long reconciliationItemId;
    private String status;
    private Instant createdAt;
    private Instant decidedAt;
    private Instant expiresAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getKind() {
        return kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public long getRequesterId() {
        return requesterId;
    }

    public void setRequesterId(long requesterId) {
        this.requesterId = requesterId;
    }

    public Long getApproverId() {
        return approverId;
    }

    public void setApproverId(Long approverId) {
        this.approverId = approverId;
    }

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public String getBucket() {
        return bucket;
    }

    public void setBucket(String bucket) {
        this.bucket = bucket;
    }

    public long getDeltaMicros() {
        return deltaMicros;
    }

    public void setDeltaMicros(long deltaMicros) {
        this.deltaMicros = deltaMicros;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public Long getReconciliationItemId() {
        return reconciliationItemId;
    }

    public void setReconciliationItemId(Long reconciliationItemId) {
        this.reconciliationItemId = reconciliationItemId;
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

    public Instant getDecidedAt() {
        return decidedAt;
    }

    public void setDecidedAt(Instant decidedAt) {
        this.decidedAt = decidedAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }
}
