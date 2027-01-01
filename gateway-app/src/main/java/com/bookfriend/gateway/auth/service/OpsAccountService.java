package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import java.time.Clock;
import java.time.Instant;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * OPS-only account recovery: resets a reader password to a one-time temporary password (returned
 * once, never logged) and revokes every refresh token so all devices must log in again.
 */
@Service
public class OpsAccountService {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final CredentialRevocationService credentialRevocationService;
    private final Clock clock;

    public OpsAccountService(
            UserMapper userMapper,
            PasswordEncoder passwordEncoder,
            CredentialRevocationService credentialRevocationService,
            Clock clock) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.credentialRevocationService = credentialRevocationService;
        this.clock = clock;
    }

    @AuditLog(action = "PASSWORD_RESET_BY_OPS", targetType = "USER", targetId = "#p1")
    @Transactional(rollbackFor = Exception.class)
    public ResetResult resetPassword(long operatorId, long userId) {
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
        String temporaryPassword = "Tmp-" + Tokens.randomBase64Url(12);
        userMapper.updatePassword(userId, passwordEncoder.encode(temporaryPassword), now);
        credentialRevocationService.revokeAll(userId, now);
        return new ResetResult(userId, temporaryPassword);
    }

    public record ResetResult(long userId, String temporaryPassword) {}
}
