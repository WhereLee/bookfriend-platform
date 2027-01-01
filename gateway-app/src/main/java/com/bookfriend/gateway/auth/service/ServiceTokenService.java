package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.aop.AuditLog;
import com.bookfriend.gateway.auth.config.AuthProperties;
import com.bookfriend.gateway.auth.mapper.ServiceTokenMapper;
import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.ServiceTokenRow;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.common.security.AuthPrincipal;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code sk-bf-} service tokens for scripts/CLI clients. The raw token is shown once at creation;
 * only its SHA-256 hash and a short display prefix are stored. Revocation writes the database first
 * and evicts the short-lived Redis lookup cache so it takes effect immediately.
 */
@Service
public class ServiceTokenService {

    private static final Logger log = LoggerFactory.getLogger(ServiceTokenService.class);
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_REVOKED = "REVOKED";
    private static final String CACHE_KEY_PREFIX = "bf:gw:svc:";
    private static final int DISPLAY_PREFIX_LENGTH = 12;
    private static final int MAX_ACTIVE_PER_USER = 10;
    private static final java.time.Duration TOKEN_TTL = java.time.Duration.ofDays(90);

    private final ServiceTokenMapper serviceTokenMapper;
    private final UserMapper userMapper;
    private final AuthProperties properties;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public ServiceTokenService(
            ServiceTokenMapper serviceTokenMapper,
            UserMapper userMapper,
            AuthProperties properties,
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            Clock clock) {
        this.serviceTokenMapper = serviceTokenMapper;
        this.userMapper = userMapper;
        this.properties = properties;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @AuditLog(action = "SERVICE_TOKEN_CREATED", targetType = "USER", targetId = "#p0")
    @Transactional(rollbackFor = Exception.class)
    public CreatedServiceToken create(long userId, String rawName) {
        String name = rawName.trim();
        if (serviceTokenMapper.countActiveByUser(userId) >= MAX_ACTIVE_PER_USER) {
            throw new ApiException(ErrorCode.CONFLICT, "有效服务令牌数量已达上限（" + MAX_ACTIVE_PER_USER + " 个），请先吊销不用的令牌");
        }
        String prefix = properties.getServiceToken().getPrefix();
        String rawToken =
                prefix + Tokens.randomBase64Url(properties.getServiceToken().getRandomBytes());
        String tokenHash = Tokens.sha256Hex(rawToken);
        Instant now = clock.instant();
        ServiceTokenRow row = new ServiceTokenRow();
        row.setUserId(userId);
        row.setName(name);
        row.setTokenPrefix(rawToken.substring(0, Math.min(DISPLAY_PREFIX_LENGTH, rawToken.length())));
        row.setTokenHash(tokenHash);
        row.setStatus(STATUS_ACTIVE);
        row.setCreatedAt(now);
        row.setExpiresAt(now.plus(TOKEN_TTL));
        serviceTokenMapper.insert(row);
        log.info(
                "service token created",
                StructuredArguments.kv("event", "service_token_created"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("tokenId", row.getId()),
                StructuredArguments.kv("tokenPrefix", row.getTokenPrefix()));
        return new CreatedServiceToken(row.getId(), row.getName(), row.getTokenPrefix(), rawToken, row.getCreatedAt());
    }

    public List<ServiceTokenView> list(long userId) {
        return serviceTokenMapper.selectByUserId(userId).stream()
                .map(ServiceTokenView::from)
                .toList();
    }

    @AuditLog(action = "SERVICE_TOKEN_REVOKED", targetType = "USER", targetId = "#p0")
    @Transactional(rollbackFor = Exception.class)
    public void revoke(long userId, long tokenId) {
        ServiceTokenRow row = serviceTokenMapper.selectById(tokenId);
        if (row == null || row.getUserId() != userId) {
            throw new ApiException(ErrorCode.NOT_FOUND, "服务令牌不存在");
        }
        if (STATUS_REVOKED.equals(row.getStatus())) {
            return;
        }
        serviceTokenMapper.revoke(tokenId, userId, clock.instant());
        evictCache(row.getTokenHash());
        log.info(
                "service token revoked",
                StructuredArguments.kv("event", "service_token_revoked"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId),
                StructuredArguments.kv("tokenId", tokenId),
                StructuredArguments.kv("tokenPrefix", row.getTokenPrefix()));
    }

    /** Revokes every ACTIVE service token of a user and evicts each cached entry immediately. */
    @Transactional(rollbackFor = Exception.class)
    public int revokeAllForUser(long userId) {
        Instant now = clock.instant();
        int revoked = 0;
        for (ServiceTokenRow row : serviceTokenMapper.selectByUserId(userId)) {
            if (!STATUS_ACTIVE.equals(row.getStatus())) {
                continue;
            }
            if (serviceTokenMapper.revoke(row.getId(), userId, now) == 1) {
                evictCache(row.getTokenHash());
                revoked++;
            }
        }
        if (revoked > 0) {
            log.info(
                    "all service tokens revoked for user",
                    StructuredArguments.kv("event", "service_tokens_revoked_all"),
                    StructuredArguments.kv("outcome", "ok"),
                    StructuredArguments.kv("userId", userId),
                    StructuredArguments.kv("revoked", revoked));
        }
        return revoked;
    }

    /** Resolves a raw {@code sk-bf-} token into a principal, or throws 401. */
    public AuthPrincipal authenticate(String rawToken) {
        String prefix = properties.getServiceToken().getPrefix();
        if (!rawToken.startsWith(prefix)) {
            throw new ApiException(ErrorCode.TOKEN_INVALID, "访问令牌无效或已过期");
        }
        String tokenHash = Tokens.sha256Hex(rawToken);
        Instant nowCheck = clock.instant();
        CachedPrincipal cached = readCache(tokenHash);
        if (cached != null) {
            if (cached.expiresAtEpochMs() > 0 && nowCheck.toEpochMilli() >= cached.expiresAtEpochMs()) {
                evictCache(tokenHash);
                throw new ApiException(ErrorCode.TOKEN_REVOKED, "服务令牌已过期，请重新签发");
            }
            return cached.toPrincipal();
        }
        ServiceTokenRow row = serviceTokenMapper.selectByTokenHash(tokenHash);
        if (row == null) {
            throw new ApiException(ErrorCode.TOKEN_INVALID, "访问令牌无效或已过期");
        }
        if (!STATUS_ACTIVE.equals(row.getStatus())) {
            throw new ApiException(ErrorCode.TOKEN_REVOKED, "访问令牌已被吊销");
        }
        Instant now = clock.instant();
        if (row.getExpiresAt() != null && !row.getExpiresAt().isAfter(now)) {
            throw new ApiException(ErrorCode.TOKEN_REVOKED, "服务令牌已过期，请重新签发");
        }
        UserRow user = userMapper.selectById(row.getUserId());
        if (user == null || !"ACTIVE".equals(user.getStatus())) {
            throw new ApiException(ErrorCode.TOKEN_REVOKED, "访问令牌已被吊销");
        }
        Instant olderThan =
                now.minus(Duration.ofSeconds(properties.getServiceToken().getLastUsedThrottleSeconds()));
        serviceTokenMapper.touchLastUsed(row.getId(), now, olderThan);
        long expiresAtEpochMs =
                row.getExpiresAt() == null ? 0L : row.getExpiresAt().toEpochMilli();
        CachedPrincipal principal =
                new CachedPrincipal(user.getId(), user.getEmail(), user.getRole(), row.getId(), expiresAtEpochMs);
        writeCache(tokenHash, principal, now);
        return principal.toPrincipal();
    }

    private CachedPrincipal readCache(String tokenHash) {
        try {
            String json = redis.opsForValue().get(CACHE_KEY_PREFIX + tokenHash);
            if (json == null) {
                return null;
            }
            return objectMapper.readValue(json, CachedPrincipal.class);
        } catch (DataAccessException e) {
            logDependencyDegraded(e);
            return null;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            evictCache(tokenHash);
            return null;
        }
    }

    private void writeCache(String tokenHash, CachedPrincipal principal, Instant now) {
        try {
            String json = objectMapper.writeValueAsString(principal);
            long ttlSeconds = properties.getServiceToken().getCacheTtlSeconds();
            if (principal.expiresAtEpochMs() > 0) {
                long untilExpiry = Math.max(1L, (principal.expiresAtEpochMs() - now.toEpochMilli()) / 1000L);
                ttlSeconds = Math.min(ttlSeconds, untilExpiry);
            }
            redis.opsForValue().set(CACHE_KEY_PREFIX + tokenHash, json, Duration.ofSeconds(ttlSeconds));
        } catch (DataAccessException e) {
            logDependencyDegraded(e);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("failed to serialize cached principal", e);
        }
    }

    private void evictCache(String tokenHash) {
        try {
            redis.delete(CACHE_KEY_PREFIX + tokenHash);
        } catch (DataAccessException e) {
            logDependencyDegraded(e);
        }
    }

    private void logDependencyDegraded(DataAccessException e) {
        log.warn(
                "redis unavailable for service token cache; falling back to database",
                StructuredArguments.kv("event", "dependency_degraded"),
                StructuredArguments.kv("outcome", "degraded"),
                StructuredArguments.kv("dependency", "redis"),
                StructuredArguments.kv("detail", e.getClass().getSimpleName()));
    }

    /** Token shown exactly once at creation. */
    public record CreatedServiceToken(long id, String name, String prefix, String token, Instant createdAt) {}

    /** Token metadata for listing (never includes the raw token or hash). */
    public record ServiceTokenView(
            long id, String name, String prefix, String status, Instant lastUsedAt, Instant createdAt) {
        static ServiceTokenView from(ServiceTokenRow row) {
            return new ServiceTokenView(
                    row.getId(),
                    row.getName(),
                    row.getTokenPrefix(),
                    row.getStatus(),
                    row.getLastUsedAt(),
                    row.getCreatedAt());
        }
    }

    /** JSON representation cached in Redis for 60s. */
    public record CachedPrincipal(long userId, String email, String role, long tokenId, long expiresAtEpochMs) {
        AuthPrincipal toPrincipal() {
            return new AuthPrincipal(userId, email, role, AuthPrincipal.TOKEN_TYPE_SERVICE, tokenId);
        }
    }
}
