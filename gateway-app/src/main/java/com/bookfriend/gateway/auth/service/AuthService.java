package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.IssuedTokens;
import com.bookfriend.gateway.auth.model.SessionResult;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.log.LogMasking;
import com.bookfriend.gateway.port.WalletProvisioner;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Reader registration, password login and refresh using BCrypt + rotating refresh tokens. */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final String ROLE_READER = "READER";
    private static final String STATUS_ACTIVE = "ACTIVE";

    private final UserMapper userMapper;
    private final WalletProvisioner walletProvisioner;
    private final PasswordEncoder passwordEncoder;
    private final RefreshTokenService refreshTokenService;
    private final CredentialRevocationService credentialRevocationService;
    private final Clock clock;
    private final String dummyPasswordHash;

    public AuthService(
            UserMapper userMapper,
            WalletProvisioner walletProvisioner,
            PasswordEncoder passwordEncoder,
            RefreshTokenService refreshTokenService,
            CredentialRevocationService credentialRevocationService,
            Clock clock) {
        this.userMapper = userMapper;
        this.walletProvisioner = walletProvisioner;
        this.passwordEncoder = passwordEncoder;
        this.refreshTokenService = refreshTokenService;
        this.credentialRevocationService = credentialRevocationService;
        this.clock = clock;
        this.dummyPasswordHash = passwordEncoder.encode("timing-equalizer-not-a-real-password");
    }

    @Transactional(rollbackFor = Exception.class)
    public SessionResult register(String rawEmail, String rawPassword) {
        String email = normalizeEmail(rawEmail);
        if (userMapper.selectByEmail(email) != null) {
            throw new ApiException(ErrorCode.EMAIL_ALREADY_REGISTERED);
        }
        Instant now = clock.instant();
        UserRow user = new UserRow();
        user.setEmail(email);
        user.setPasswordHash(passwordEncoder.encode(rawPassword));
        user.setRole(ROLE_READER);
        user.setStatus(STATUS_ACTIVE);
        user.setCreatedAt(now);
        user.setUpdatedAt(now);
        try {
            userMapper.insert(user);
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.EMAIL_ALREADY_REGISTERED);
        }
        walletProvisioner.openWallet(user.getId());
        log.info(
                "user registered",
                StructuredArguments.kv("event", "user_registered"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", user.getId()),
                StructuredArguments.kv("email", LogMasking.maskEmail(email)));
        IssuedTokens tokens = refreshTokenService.startFamily(user);
        return new SessionResult(user.getId(), user.getEmail(), user.getRole(), tokens, user.isMustChangePassword());
    }

    /** Password login without device metadata (kept for internal callers/tests). */
    @Transactional(rollbackFor = Exception.class)
    public SessionResult login(String rawEmail, String rawPassword) {
        return login(rawEmail, rawPassword, "web-browser", null);
    }

    /** Password login recording client label / user agent for the reader device list. */
    @Transactional(rollbackFor = Exception.class)
    public SessionResult login(String rawEmail, String rawPassword, String clientName, String userAgent) {
        String email = normalizeEmail(rawEmail);
        UserRow user = userMapper.selectByEmail(email);
        String hash = user == null ? dummyPasswordHash : user.getPasswordHash();
        boolean matched = passwordEncoder.matches(rawPassword, hash);
        if (user == null || !matched) {
            log.warn(
                    "user login failed",
                    StructuredArguments.kv("event", "user_login_failed"),
                    StructuredArguments.kv("outcome", "rejected"),
                    StructuredArguments.kv("email", LogMasking.maskEmail(email)),
                    StructuredArguments.kv("reason", "bad_credentials"));
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS);
        }
        if (user.isMustChangePassword()
                && user.getPwdExpiresAt() != null
                && user.getPwdExpiresAt().isBefore(clock.instant())) {
            log.warn(
                    "user login failed",
                    StructuredArguments.kv("event", "user_login_failed"),
                    StructuredArguments.kv("outcome", "rejected"),
                    StructuredArguments.kv("userId", user.getId()),
                    StructuredArguments.kv("reason", "temporary_password_expired"));
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS, "临时密码已过期，请联系运营重新重置");
        }
        if (!STATUS_ACTIVE.equals(user.getStatus())) {
            log.warn(
                    "user login failed",
                    StructuredArguments.kv("event", "user_login_failed"),
                    StructuredArguments.kv("outcome", "rejected"),
                    StructuredArguments.kv("userId", user.getId()),
                    StructuredArguments.kv("reason", "disabled"));
            throw new ApiException(ErrorCode.FORBIDDEN, "账号已被停用");
        }
        log.info(
                "user login succeeded",
                StructuredArguments.kv("event", "user_login_succeeded"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", user.getId()),
                StructuredArguments.kv("email", LogMasking.maskEmail(email)));
        IssuedTokens tokens = refreshTokenService.startFamily(user, clientName, userAgent);
        return new SessionResult(user.getId(), user.getEmail(), user.getRole(), tokens, user.isMustChangePassword());
    }

    /**
     * Verifies the current password, stores the new bcrypt hash, revokes every existing refresh
     * token and returns a fresh token family so the calling device stays signed in while other
     * devices must log in again.
     */
    @AuditLog(action = "PASSWORD_CHANGED", targetType = "USER", targetId = "#p0")
    @Transactional(rollbackFor = Exception.class)
    public IssuedTokens changePassword(
            long userId, String currentPassword, String newPassword, String clientName, String userAgent) {
        UserRow user = userMapper.selectById(userId);
        if (user == null || !STATUS_ACTIVE.equals(user.getStatus())) {
            throw new ApiException(ErrorCode.FORBIDDEN, "账号不可用");
        }
        if (currentPassword == null || !passwordEncoder.matches(currentPassword, user.getPasswordHash())) {
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS, "当前密码不正确");
        }
        if (newPassword == null || newPassword.length() < 8 || newPassword.length() > 72) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "新密码长度需为 8–72 位");
        }
        if (newPassword.equals(currentPassword)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "新密码不能与当前密码相同");
        }
        Instant now = clock.instant();
        userMapper.updatePassword(userId, passwordEncoder.encode(newPassword), now);
        credentialRevocationService.revokeAll(userId, now);
        log.info(
                "password changed",
                StructuredArguments.kv("event", "password_changed"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId));
        return refreshTokenService.startFamily(user, clientName, userAgent);
    }

    /** Delegates to {@link RefreshTokenService#rotate(String)} which owns the rotation transaction. */
    public IssuedTokens refresh(String rawRefreshToken) {
        return refreshTokenService.rotate(rawRefreshToken);
    }

    /** Revokes the refresh-token family presented at logout (idempotent). */
    public void logout(String rawRefreshToken) {
        refreshTokenService.revoke(rawRefreshToken);
    }

    private static String normalizeEmail(String rawEmail) {
        return rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
    }
}
