package com.bookfriend.gateway.admin.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.port.OpsScopeGuard;
import com.bookfriend.gateway.port.OutboxOpsPort;
import java.util.Locale;
import java.util.Set;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** PAY-NEW-3: ops query and replay of outbox events (dead-letter view + manual retry). */
@Service
@PreAuthorize("hasRole('OPS')")
public class OpsOutboxService {

    private static final Set<String> STATUSES = Set.of("PENDING", "SENDING", "PUBLISHED", "FAILED");

    private final OutboxOpsPort outboxOpsPort;
    private final OpsScopeGuard opsScope;

    public OpsOutboxService(OutboxOpsPort outboxOpsPort, OpsScopeGuard opsScope) {
        this.outboxOpsPort = outboxOpsPort;
        this.opsScope = opsScope;
    }

    public OutboxOpsPort.Page list(String rawStatus, Long beforeId, Integer rawLimit) {
        String status = rawStatus == null || rawStatus.isBlank()
                ? null
                : rawStatus.trim().toUpperCase(Locale.ROOT);
        if (status != null && !STATUSES.contains(status)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "status 过滤值不正确");
        }
        int limit = rawLimit == null ? 50 : rawLimit;
        if (limit < 1 || limit > 200) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "limit 取值范围 1-200");
        }
        return outboxOpsPort.list(status, beforeId, limit);
    }

    @AuditLog(action = "OUTBOX_EVENT_REPLAYED", targetType = "OUTBOX_EVENT", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public OutboxOpsPort.OutboxEventView replay(long operatorId, long eventId) {
        opsScope.requireAny("ADMIN");
        if (!outboxOpsPort.replay(eventId)) {
            throw new ApiException(ErrorCode.CONFLICT, "仅 FAILED 状态的事件可以重放");
        }
        return outboxOpsPort.list("PENDING", null, 200).items().stream()
                .filter(item -> item.id() == eventId)
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.CONFLICT, "事件状态已变化，请刷新后重试"));
    }
}
