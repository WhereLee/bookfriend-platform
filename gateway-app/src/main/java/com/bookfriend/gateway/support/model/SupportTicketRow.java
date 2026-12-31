package com.bookfriend.gateway.support.model;

import java.time.Instant;

/** Row model for {@code support_tickets} (plus joined reader email on ops queries). */
public class SupportTicketRow {

    private Long id;
    private String ticketNo;
    private long userId;
    private String category;
    private String subject;
    private String requestId;
    private String orderNo;
    private String status;
    private String resolution;
    private String resolutionNote;
    private Long assignedOpsId;
    private String userEmail;
    private Instant createdAt;
    private Instant updatedAt;
    private Instant resolvedAt;
    private Instant closedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getTicketNo() {
        return ticketNo;
    }

    public void setTicketNo(String ticketNo) {
        this.ticketNo = ticketNo;
    }

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getSubject() {
        return subject;
    }

    public void setSubject(String subject) {
        this.subject = subject;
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

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getResolution() {
        return resolution;
    }

    public void setResolution(String resolution) {
        this.resolution = resolution;
    }

    public String getResolutionNote() {
        return resolutionNote;
    }

    public void setResolutionNote(String resolutionNote) {
        this.resolutionNote = resolutionNote;
    }

    public Long getAssignedOpsId() {
        return assignedOpsId;
    }

    public void setAssignedOpsId(Long assignedOpsId) {
        this.assignedOpsId = assignedOpsId;
    }

    public String getUserEmail() {
        return userEmail;
    }

    public void setUserEmail(String userEmail) {
        this.userEmail = userEmail;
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

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public void setResolvedAt(Instant resolvedAt) {
        this.resolvedAt = resolvedAt;
    }

    public Instant getClosedAt() {
        return closedAt;
    }

    public void setClosedAt(Instant closedAt) {
        this.closedAt = closedAt;
    }

    private Instant firstResponseDueAt;
    private Instant resolveDueAt;
    private Instant firstRespondedAt;
    private Instant firstResponseBreachedAt;
    private Instant resolveBreachedAt;
    private String refundNo;

    public Instant getFirstResponseDueAt() {
        return firstResponseDueAt;
    }

    public void setFirstResponseDueAt(Instant firstResponseDueAt) {
        this.firstResponseDueAt = firstResponseDueAt;
    }

    public Instant getResolveDueAt() {
        return resolveDueAt;
    }

    public void setResolveDueAt(Instant resolveDueAt) {
        this.resolveDueAt = resolveDueAt;
    }

    public Instant getFirstRespondedAt() {
        return firstRespondedAt;
    }

    public void setFirstRespondedAt(Instant firstRespondedAt) {
        this.firstRespondedAt = firstRespondedAt;
    }

    public Instant getFirstResponseBreachedAt() {
        return firstResponseBreachedAt;
    }

    public void setFirstResponseBreachedAt(Instant firstResponseBreachedAt) {
        this.firstResponseBreachedAt = firstResponseBreachedAt;
    }

    public Instant getResolveBreachedAt() {
        return resolveBreachedAt;
    }

    public void setResolveBreachedAt(Instant resolveBreachedAt) {
        this.resolveBreachedAt = resolveBreachedAt;
    }

    public String getRefundNo() {
        return refundNo;
    }

    public void setRefundNo(String refundNo) {
        this.refundNo = refundNo;
    }
}
