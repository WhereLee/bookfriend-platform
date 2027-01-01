package com.bookfriend.gateway.aop.service;

import com.bookfriend.gateway.aop.AuditJsonMasker;
import com.bookfriend.gateway.aop.AuditMapper;
import com.bookfriend.gateway.aop.model.AuditLogRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;

/** Read-only audit log query owned by the aop (audit) module. */
@Service
public class AuditQueryService {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;

    private final AuditMapper auditMapper;

    public AuditQueryService(AuditMapper auditMapper) {
        this.auditMapper = auditMapper;
    }

    public Page<AuditLogView> auditLogs(
            String actorId, String action, String targetType, String targetId, Long beforeId, Integer limit) {
        int size = normalizeLimit(limit);
        List<AuditLogRow> rows = auditMapper.selectPage(
                blankToNull(actorId),
                blankToNull(action),
                blankToNull(targetType),
                blankToNull(targetId),
                beforeId,
                size + 1);
        boolean hasMore = rows.size() > size;
        List<AuditLogRow> page = hasMore ? rows.subList(0, size) : rows;
        List<AuditLogView> items = page.stream()
                .map(row -> new AuditLogView(
                        row.getId(),
                        row.getActorType(),
                        row.getActorId(),
                        row.getAction(),
                        row.getTargetType(),
                        row.getTargetId(),
                        AuditJsonMasker.mask(row.getBeforeJson()),
                        AuditJsonMasker.mask(row.getAfterJson()),
                        row.getTraceId(),
                        row.getCreatedAt()))
                .toList();
        Long next = hasMore ? items.get(items.size() - 1).id() : null;
        return new Page<>(items, next);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static int normalizeLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "limit 必须在 1 到 " + MAX_LIMIT + " 之间");
        }
        return limit;
    }

    public record Page<T>(List<T> items, Long nextBeforeId) {}

    public record AuditLogView(
            Long id,
            String actorType,
            String actorId,
            String action,
            String targetType,
            String targetId,
            String beforeJson,
            String afterJson,
            String traceId,
            Instant createdAt) {}
}
