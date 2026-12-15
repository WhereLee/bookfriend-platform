package com.bookfriend.foundation.common.audit;

import java.time.LocalDateTime;

public record AuditRecord(
        long id,
        String actorType,
        long actorId,
        String action,
        String targetType,
        long targetId,
        String requestId,
        String detailJson,
        LocalDateTime createdAt) {
}
