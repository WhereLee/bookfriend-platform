package com.bookfriend.gateway.port;

import java.time.Instant;
import java.util.List;

/** Read-only audit-trail lookup by target (aop implements); callers never see audit_rows/mappers. */
public interface AuditTrailQuery {

    /** Newest-first audit rows for one target, capped at {@code limit}. */
    List<AuditEntry> latestForTarget(String targetType, String targetId, int limit);

    /**
     * SUP-28: newest-first keyset page (id descending) for one target; {@code beforeId == null}
     * starts at the newest row. Callers can page until a short page instead of silently truncating.
     */
    List<AuditEntry> pageForTarget(String targetType, String targetId, Long beforeId, int limit);

    record AuditEntry(
            Long id,
            String actorType,
            String actorId,
            String action,
            String targetType,
            String targetId,
            String afterJson,
            Instant createdAt) {}
}
