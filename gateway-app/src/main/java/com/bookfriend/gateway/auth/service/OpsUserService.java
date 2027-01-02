package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.port.OpsScopeGuard;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Clock;
import java.time.Instant;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ops user status management: disabling a reader revokes all refresh tokens and service tokens so
 * the account loses access beyond the short access-token TTL; self-disable and disabling the last
 * active ops account are refused.
 */
@Service
@PreAuthorize("hasRole('OPS')")
public class OpsUserService {

    private static final Logger log = LoggerFactory.getLogger(OpsUserService.class);
    private static final String ACTIVE = "ACTIVE";
    private static final String DISABLED = "DISABLED";

    private final UserMapper userMapper;
    private final CredentialRevocationService credentialRevocationService;
    private final OpsScopeGuard opsScope;
    private final Clock clock;

    public OpsUserService(
            UserMapper userMapper,
            CredentialRevocationService credentialRevocationService,
            OpsScopeGuard opsScope,
            Clock clock) {
        this.userMapper = userMapper;
        this.credentialRevocationService = credentialRevocationService;
        this.opsScope = opsScope;
        this.clock = clock;
    }

    @Transactional(rollbackFor = Exception.class)
    @AuditLog(action = "USER_STATUS_UPDATE", targetType = "USER", targetId = "#p1")
    public UserStatusView updateStatus(long operatorId, long userId, @Valid @NotNull UpdateStatusRequest request) {
        opsScope.requireAny("ADMIN");
        String status = request.status();
        if (!ACTIVE.equals(status) && !DISABLED.equals(status)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "status 仅支持 ACTIVE 或 DISABLED");
        }
        String reason = request.reason() == null ? "" : request.reason().trim();
        if (reason.isEmpty() || reason.length() > 255) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "原因必填且不超过 255 字");
        }
        if (operatorId == userId && DISABLED.equals(status)) {
            throw new ApiException(ErrorCode.CONFLICT, "不能停用当前登录账号");
        }
        UserRow user = userMapper.selectById(userId);
        if (user == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "用户不存在");
        }
        // OPS-9: audit before = stored status/role rather than the request body.
        java.util.Map<String, Object> before = new java.util.LinkedHashMap<>();
        before.put("status", user.getStatus());
        before.put("role", user.getRole());
        com.bookfriend.gateway.aop.AuditBeforeContext.set(before);
        if (DISABLED.equals(status)
                && "OPS".equals(user.getRole())
                && userMapper.countActiveOpsExcluding(userId) == 0) {
            throw new ApiException(ErrorCode.CONFLICT, "不能停用最后一个启用中的运营账号");
        }
        Instant now = clock.instant();
        if (!status.equals(user.getStatus())) {
            int updated = userMapper.updateStatus(userId, status, now);
            if (updated != 1) {
                throw new IllegalStateException("user status update affected " + updated);
            }
            // Every status change (disable or re-enable) invalidates all outstanding credentials;
            // a re-enabled account must sign in again instead of reusing pre-disable tokens.
            credentialRevocationService.revokeAll(userId, now);
            log.info(
                    "user status updated",
                    StructuredArguments.kv("event", "user_status_updated"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("userId", userId),
                    StructuredArguments.kv("status", status),
                    StructuredArguments.kv("operatorId", operatorId),
                    StructuredArguments.kv("reason", reason));
        }
        return new UserStatusView(userId, user.getEmail(), user.getRole(), status, now);
    }

    public record UpdateStatusRequest(@NotBlank String status, String reason) {}

    public record UserStatusView(long id, String email, String role, String status, Instant updatedAt) {}
}
