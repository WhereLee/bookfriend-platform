package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.aop.AuditBeforeContext;
import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.port.OpsScopeGuard;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * OPS-only account recovery: resets a reader password to a one-time temporary password (returned
 * once, never logged) and revokes every refresh token so all devices must log in again.
 */
@Service
@PreAuthorize("hasRole('OPS')")
public class OpsAccountService {

    /** AUTH-NEW-3 / D5: OPS-issued temporary passwords expire 24h after issue. */
    static final Duration TEMP_PASSWORD_TTL = Duration.ofHours(24);

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final CredentialRevocationService credentialRevocationService;
    private final OpsScopeGuard opsScope;
    private final Clock clock;

    public OpsAccountService(
            UserMapper userMapper,
            PasswordEncoder passwordEncoder,
            CredentialRevocationService credentialRevocationService,
            OpsScopeGuard opsScope,
            Clock clock) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.credentialRevocationService = credentialRevocationService;
        this.opsScope = opsScope;
        this.clock = clock;
    }

    @AuditLog(action = "PASSWORD_RESET_BY_OPS", targetType = "USER", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public ResetResult resetPassword(long operatorId, long userId, String rawReason) {
        opsScope.requireAny("ADMIN");
        String reason = rawReason == null ? "" : rawReason.trim();
        if (reason.isEmpty() || reason.length() > 120) {
            // OPS-6: the operator must record why a password was reset (audited with the action).
            throw new ApiException(ErrorCode.INVALID_REQUEST, "请填写重置原因（120 字以内）");
        }
        UserRow user = userMapper.selectById(userId);
        if (user == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "用户不存在");
        }
        if ("OPS".equals(user.getRole())) {
            // OPS-6: operator passwords cannot be reset through the reader-recovery endpoint
            // (nor by another operator) — that would hand over an OPS session's credentials.
            throw new ApiException(ErrorCode.FORBIDDEN, "不能通过该接口重置运营账号密码");
        }
        Instant now = clock.instant();
        Instant expiresAt = now.plus(TEMP_PASSWORD_TTL);
        String temporaryPassword = "Tmp-" + Tokens.randomBase64Url(12);
        AuditBeforeContext.set(Map.of(
                "reason", reason, "mustChangePassword", user.isMustChangePassword(), "temporaryPasswordIssued", false));
        userMapper.updateTemporaryPassword(userId, passwordEncoder.encode(temporaryPassword), expiresAt, now);
        credentialRevocationService.revokeAll(userId, now);
        return new ResetResult(userId, temporaryPassword, expiresAt);
    }

    public record ResetResult(long userId, String temporaryPassword, Instant expiresAt) {}
}
