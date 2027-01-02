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
        // OPS-16: action/targetType/actorId filters are validated before reaching SQL equality.
        String cleanAction = normalizeCode(action, "action", "^[A-Z][A-Z0-9_]{2,39}$", 40);
        String cleanTargetType = normalizeCode(targetType, "targetType", "^[A-Z][A-Z0-9_]{1,31}$", 32);
        String cleanActorId = blankToNull(actorId);
        if (cleanActorId != null && cleanActorId.length() > 64) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "actorId 长度不能超过 64 个字符");
        }
        List<AuditLogRow> rows = auditMapper.selectPage(
                cleanActorId, cleanAction, cleanTargetType, blankToNull(targetId), beforeId, size + 1);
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

    private static String normalizeCode(String raw, String field, String pattern, int maxLength) {
        String value = blankToNull(raw);
        if (value == null) {
            return null;
        }
        if (value.length() > maxLength || !value.matches(pattern)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, field + " 格式不正确");
        }
        return value;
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
