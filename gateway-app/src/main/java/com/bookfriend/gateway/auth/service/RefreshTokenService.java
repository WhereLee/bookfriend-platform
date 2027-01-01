package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.auth.config.AuthProperties;
import com.bookfriend.gateway.auth.mapper.RefreshTokenMapper;
import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.IssuedTokens;
import com.bookfriend.gateway.auth.model.RefreshTokenRow;
import com.bookfriend.gateway.auth.model.RefreshTokenSessionRow;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Opaque refresh tokens with rotation and family-wide reuse detection.
 *
 * <p>Only the SHA-256 hash is stored. Presenting an already-rotated or revoked token revokes every
 * token in its family and rejects the request.
 */
@Service
public class RefreshTokenService {

    private static final Logger log = LoggerFactory.getLogger(RefreshTokenService.class);
    private static final String TOKEN_PREFIX = "rt_";
    private static final Pattern FAMILY_ID = Pattern.compile("^[A-Za-z0-9]{8,64}$");
    private static final int CLIENT_NAME_MAX = 64;
    private static final int USER_AGENT_MAX = 255;

    private final RefreshTokenMapper refreshTokenMapper;
    private final UserMapper userMapper;
    private final JwtTokenService jwtTokenService;
    private final AuthProperties properties;
    private final Clock clock;

    public RefreshTokenService(
            RefreshTokenMapper refreshTokenMapper,
            UserMapper userMapper,
            JwtTokenService jwtTokenService,
            AuthProperties properties,
            Clock clock) {
        this.refreshTokenMapper = refreshTokenMapper;
        this.userMapper = userMapper;
        this.jwtTokenService = jwtTokenService;
        this.properties = properties;
        this.clock = clock;
    }

    /** Starts a new token family after a successful login / registration / device authorization. */
    @Transactional(rollbackFor = Exception.class)
    public IssuedTokens startFamily(UserRow user) {
        return startFamily(user, null, null);
    }

    /** Starts a new token family carrying optional session metadata for the device list. */
    @Transactional(rollbackFor = Exception.class)
    public IssuedTokens startFamily(UserRow user, String clientName, String userAgent) {
        return issueInFamily(
                user, Tokens.randomHex(16), truncate(clientName, CLIENT_NAME_MAX), truncate(userAgent, USER_AGENT_MAX));
    }

    /**
     * Rotates a refresh token; a replayed token revokes its whole family. The family revocation must
     * survive the rejected request, so {@link ApiException} does not roll this transaction back.
     */
    @Transactional(rollbackFor = Exception.class, noRollbackFor = ApiException.class)
    public IssuedTokens rotate(String rawToken) {
        Instant now = clock.instant();
        String tokenHash = Tokens.sha256Hex(rawToken);
        RefreshTokenRow row = refreshTokenMapper.selectByTokenHash(tokenHash);
        if (row == null) {
            throw new ApiException(ErrorCode.TOKEN_INVALID, "刷新令牌无效");
        }
        if (row.getRevokedAt() != null) {
            refreshTokenMapper.revokeFamily(row.getFamilyId(), now);
            log.warn(
                    "refresh token reuse detected; family revoked",
                    StructuredArguments.kv("event", "token_reuse_detected"),
                    StructuredArguments.kv("outcome", "rejected"),
                    StructuredArguments.kv("userId", row.getUserId()),
                    StructuredArguments.kv("familyId", row.getFamilyId()));
            throw new ApiException(ErrorCode.TOKEN_REVOKED, "刷新令牌已被使用或吊销，请重新登录");
        }
        if (!row.getExpiresAt().isAfter(now)) {
            throw new ApiException(ErrorCode.TOKEN_INVALID, "刷新令牌已过期，请重新登录");
        }
        UserRow user = userMapper.selectById(row.getUserId());
        if (user == null || !"ACTIVE".equals(user.getStatus())) {
            throw new ApiException(ErrorCode.TOKEN_REVOKED, "账号不可用");
        }
        String newRaw = TOKEN_PREFIX + Tokens.randomBase64Url(32);
        String newHash = Tokens.sha256Hex(newRaw);
        int rotated = refreshTokenMapper.markRotated(tokenHash, newHash, now);
        if (rotated == 0) {
            refreshTokenMapper.revokeFamily(row.getFamilyId(), now);
            log.warn(
                    "concurrent refresh token reuse detected; family revoked",
                    StructuredArguments.kv("event", "token_reuse_detected"),
                    StructuredArguments.kv("outcome", "rejected"),
                    StructuredArguments.kv("userId", row.getUserId()),
                    StructuredArguments.kv("familyId", row.getFamilyId()));
            throw new ApiException(ErrorCode.TOKEN_REVOKED, "刷新令牌已被使用或吊销，请重新登录");
        }
        RefreshTokenRow next =
                newTokenRow(row.getUserId(), newHash, row.getFamilyId(), now, row.getClientName(), row.getUserAgent());
        refreshTokenMapper.insert(next);
        JwtTokenService.IssuedAccessToken access =
                jwtTokenService.issue(user.getId(), user.getEmail(), user.getRole(), currentTokenVersion(user.getId()));
        log.info(
                "refresh token rotated",
                StructuredArguments.kv("event", "token_refreshed"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", user.getId()),
                StructuredArguments.kv("familyId", row.getFamilyId()));
        return new IssuedTokens(access.token(), newRaw, access.expiresInSeconds());
    }

    /** Revokes the family of the supplied refresh token; idempotent and silent for unknown tokens. */
    @Transactional(rollbackFor = Exception.class)
    public void revoke(String rawToken) {
        RefreshTokenRow row = refreshTokenMapper.selectByTokenHash(Tokens.sha256Hex(rawToken));
        if (row != null) {
            refreshTokenMapper.revokeFamily(row.getFamilyId(), clock.instant());
        }
    }

    /** Revokes every active refresh token of the user (used after password change / ops reset). */
    @Transactional(rollbackFor = Exception.class)
    public void revokeAllForUser(long userId) {
        refreshTokenMapper.revokeAllByUser(userId, clock.instant());
    }

    /** Revokes one session family owned by the user; returns false when nothing was revoked. */
    @Transactional(rollbackFor = Exception.class)
    public boolean revokeFamilyForUser(long userId, String familyId) {
        if (familyId == null || !FAMILY_ID.matcher(familyId).matches()) {
            return false;
        }
        return refreshTokenMapper.revokeFamilyForUser(userId, familyId, clock.instant()) > 0;
    }

    /** Active sessions (families with at least one non-revoked, unexpired token), newest first. */
    public List<SessionView> listSessions(long userId) {
        Instant now = clock.instant();
        return refreshTokenMapper.selectActiveSessions(userId, now).stream()
                .map(RefreshTokenService::toSessionView)
                .toList();
    }

    private static SessionView toSessionView(RefreshTokenSessionRow row) {
        return new SessionView(
                row.getFamilyId(), row.getClientName(), row.getUserAgent(), row.getCreatedAt(), row.getLastSeenAt());
    }

    private IssuedTokens issueInFamily(UserRow user, String familyId, String clientName, String userAgent) {
        Instant now = clock.instant();
        String raw = TOKEN_PREFIX + Tokens.randomBase64Url(32);
        refreshTokenMapper.insert(
                newTokenRow(user.getId(), Tokens.sha256Hex(raw), familyId, now, clientName, userAgent));
        JwtTokenService.IssuedAccessToken access =
                jwtTokenService.issue(user.getId(), user.getEmail(), user.getRole(), currentTokenVersion(user.getId()));
        return new IssuedTokens(access.token(), raw, access.expiresInSeconds());
    }

    private int currentTokenVersion(long userId) {
        Integer version = userMapper.selectTokenVersion(userId);
        return version == null ? 0 : version;
    }

    private RefreshTokenRow newTokenRow(
            long userId, String tokenHash, String familyId, Instant now, String clientName, String userAgent) {
        RefreshTokenRow row = new RefreshTokenRow();
        row.setUserId(userId);
        row.setTokenHash(tokenHash);
        row.setFamilyId(familyId);
        row.setExpiresAt(now.plus(properties.getJwt().getRefreshTtl()));
        row.setCreatedAt(now);
        row.setClientName(clientName);
        row.setUserAgent(userAgent);
        row.setLastSeenAt(now);
        return row;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    /** Reader-facing session summary; never exposes token hashes. */
    public record SessionView(
            String familyId, String clientName, String userAgent, Instant createdAt, Instant lastSeenAt) {}
}
