package com.bookfriend.gateway.reconciliation.model;

import java.time.Instant;

/** Row model for {@code reconciliation_items} (append-only diffs; only status/note/resolver change). */
public class ReconciliationItemRow {

    private Long id;
    private Long runId;
    private String kind;
    private String requestId;
    private String orderNo;
    private Long channelId;
    private long localMicros;
    private long externalMicros;
    private long diffMicros;
    private String type;
    private String status;
    private Long resolvedBy;
    private String note;
    private Instant createdAt;
    private Instant resolvedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getRunId() {
        return runId;
    }

    public void setRunId(Long runId) {
        this.runId = runId;
    }

    public String getKind() {
        return kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public String getOrderNo() {
        return orderNo;
    }

    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    public Long getChannelId() {
        return channelId;
    }

    public void setChannelId(Long channelId) {
        this.channelId = channelId;
    }

    public long getLocalMicros() {
        return localMicros;
    }

    public void setLocalMicros(long localMicros) {
        this.localMicros = localMicros;
    }

    public long getExternalMicros() {
        return externalMicros;
    }

    public void setExternalMicros(long externalMicros) {
        this.externalMicros = externalMicros;
    }

    public long getDiffMicros() {
        return diffMicros;
    }

    public void setDiffMicros(long diffMicros) {
        this.diffMicros = diffMicros;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Long getResolvedBy() {
        return resolvedBy;
    }

    public void setResolvedBy(Long resolvedBy) {
        this.resolvedBy = resolvedBy;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public void setResolvedAt(Instant resolvedAt) {
        this.resolvedAt = resolvedAt;
    }
}
