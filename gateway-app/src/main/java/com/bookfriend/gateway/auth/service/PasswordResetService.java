package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.auth.mapper.PasswordResetCodeMapper;
import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.PasswordResetCodeRow;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.notify.service.OutboundMessageService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.regex.Pattern;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Self-service password recovery through the mock email channel: a 6-digit code (hashed at rest,
 * 10 minute TTL, 5 attempts, single use) is "sent" to the reader's email; a matching code sets the
 * new password and revokes every refresh token. Responses never reveal whether an email exists.
 */
@Service
public class PasswordResetService {

    private static final Logger log = LoggerFactory.getLogger(PasswordResetService.class);
    private static final Pattern CODE_PATTERN = Pattern.compile("^[0-9]{6}$");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int CODE_TTL_MINUTES = 10;
    private static final int RESEND_WINDOW_SECONDS = 60;
    private static final int MAX_ATTEMPTS = 5;
    private static final int PASSWORD_MIN = 8;
    private static final int PASSWORD_MAX = 72;
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String TEMPLATE = "PASSWORD_RESET";

    private final UserMapper userMapper;
    private final PasswordResetCodeMapper codeMapper;
    private final OutboundMessageService outboundMessageService;
    private final PasswordEncoder passwordEncoder;
    private final RefreshTokenService refreshTokenService;
    private final Clock clock;

    public PasswordResetService(
            UserMapper userMapper,
            PasswordResetCodeMapper codeMapper,
            OutboundMessageService outboundMessageService,
            PasswordEncoder passwordEncoder,
            RefreshTokenService refreshTokenService,
            Clock clock) {
        this.userMapper = userMapper;
        this.codeMapper = codeMapper;
        this.outboundMessageService = outboundMessageService;
        this.passwordEncoder = passwordEncoder;
        this.refreshTokenService = refreshTokenService;
        this.clock = clock;
    }

    /**
     * Issues a code when the account exists, is active and has not requested one in the last 60s;
     * otherwise silently does nothing (the controller always returns the same generic message).
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean requestReset(String rawEmail) {
        String email = normalizeEmail(rawEmail);
        if (email.isEmpty()) {
            return false;
        }
        UserRow user = userMapper.selectByEmail(email);
        if (user == null || !STATUS_ACTIVE.equals(user.getStatus())) {
            return false;
        }
        Instant now = clock.instant();
        if (codeMapper.countRecentByUser(user.getId(), now.minusSeconds(RESEND_WINDOW_SECONDS)) > 0) {
            return false;
        }
        String code = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
        PasswordResetCodeRow row = new PasswordResetCodeRow();
        row.setUserId(user.getId());
        row.setCodeHash(Tokens.sha256Hex(code));
        row.setChannel(OutboundMessageService.CHANNEL_EMAIL);
        row.setRecipient(email);
        row.setAttempts(0);
        row.setExpiresAt(now.plusSeconds(CODE_TTL_MINUTES * 60L));
        row.setCreatedAt(now);
        codeMapper.insert(row);
        outboundMessageService.sendEmail(
                email,
                TEMPLATE,
                "BookFriend 找回密码验证码",
                "你的 BookFriend 验证码是 " + code + "，" + CODE_TTL_MINUTES + " 分钟内有效；若非本人操作请忽略。",
                code);
        log.info(
                "password reset code issued",
                StructuredArguments.kv("event", "password_reset_code_issued"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", user.getId()),
                StructuredArguments.kv("channel", row.getChannel()));
        return true;
    }

    /** Verifies the latest code and sets the new password; revokes every existing session. */
    // ApiException (wrong/expired code) must not roll back the failed-attempt counter.
    @Transactional(rollbackFor = Exception.class, noRollbackFor = ApiException.class)
    public void resetPassword(String rawEmail, String rawCode, String rawNewPassword) {
        String email = normalizeEmail(rawEmail);
        String code = rawCode == null ? "" : rawCode.trim();
        String newPassword = rawNewPassword == null ? "" : rawNewPassword;
        if (!CODE_PATTERN.matcher(code).matches()) {
            throw invalidCode();
        }
        if (newPassword.length() < PASSWORD_MIN || newPassword.length() > PASSWORD_MAX) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "新密码长度需为 8–72 位");
        }
        UserRow user = userMapper.selectByEmail(email);
        if (user == null || !STATUS_ACTIVE.equals(user.getStatus())) {
            throw invalidCode();
        }
        Instant now = clock.instant();
        PasswordResetCodeRow row = codeMapper.selectLatestForUpdate(user.getId());
        if (row == null
                || row.getConsumedAt() != null
                || !row.getExpiresAt().isAfter(now)
                || row.getAttempts() >= MAX_ATTEMPTS) {
            throw invalidCode();
        }
        byte[] expected = row.getCodeHash().getBytes(StandardCharsets.UTF_8);
        byte[] actual = Tokens.sha256Hex(code).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, actual)) {
            codeMapper.incrementAttempts(row.getId());
            throw invalidCode();
        }
        if (codeMapper.consume(row.getId(), now) != 1) {
            throw invalidCode();
        }
        userMapper.updatePassword(user.getId(), passwordEncoder.encode(newPassword), now);
        refreshTokenService.revokeAllForUser(user.getId());
        log.info(
                "password reset self-service completed",
                StructuredArguments.kv("event", "password_reset_self"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", user.getId()));
    }

    private static ApiException invalidCode() {
        return new ApiException(ErrorCode.INVALID_REQUEST, "验证码不正确或已过期");
    }

    private static String normalizeEmail(String rawEmail) {
        return rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
    }
}
