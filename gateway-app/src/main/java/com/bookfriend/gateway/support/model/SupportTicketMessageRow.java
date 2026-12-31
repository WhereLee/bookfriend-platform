package com.bookfriend.gateway.support.model;

import java.time.Instant;

/** Row model for one message inside a reader dispute ticket thread. */
public class SupportTicketMessageRow {

    private Long id;
    private long ticketId;
    private String authorRole;
    private long authorId;
    private String body;
    private Instant createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public long getTicketId() {
        return ticketId;
    }

    public void setTicketId(long ticketId) {
        this.ticketId = ticketId;
    }

    public String getAuthorRole() {
        return authorRole;
    }

    public void setAuthorRole(String authorRole) {
        this.authorRole = authorRole;
    }

    public long getAuthorId() {
        return authorId;
    }

    public void setAuthorId(long authorId) {
        this.authorId = authorId;
    }

    public String getBody() {
        return body;
    }

    public void setBody(String body) {
        this.body = body;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    private Long assistantRunId;

    public Long getAssistantRunId() {
        return assistantRunId;
    }

    public void setAssistantRunId(Long assistantRunId) {
        this.assistantRunId = assistantRunId;
    }
}
