package com.bookfriend.foundation.account.service;

import com.bookfriend.foundation.account.persistence.RefreshTokenMapper;
import com.bookfriend.foundation.account.persistence.RefreshTokenRow;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RefreshTokenService {

    private static final Duration TTL = Duration.ofDays(7);
    private static final int TOKEN_BYTES = 32;
    private static final int PURGE_BATCH_SIZE = 500;
    private static final int MAX_PURGE_BATCHES = 20;

    private final RefreshTokenMapper mapper;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public RefreshTokenService(RefreshTokenMapper mapper, Clock clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    public IssuedToken issue(long userId, String uaHash, String ipHash) {
        return issueInFamily(userId, UUID.randomUUID().toString(), uaHash, ipHash);
    }

    @Transactional(noRollbackFor = AccountExceptions.TokenReuseException.class)
    public Rotation rotate(String rawToken, String uaHash, String ipHash) {
        RefreshTokenRow current = mapper.findByHash(hash(rawToken));
        if (current == null) {
            throw new AccountExceptions.InvalidCredentialsException();
        }
        LocalDateTime now = LocalDateTime.now(clock);
        if (current.revokedAt() != null) {
            mapper.revokeFamily(current.familyId(), now);
            throw new AccountExceptions.TokenReuseException();
        }
        if (!current.expiresAt().isAfter(now)) {
            throw new AccountExceptions.InvalidCredentialsException();
        }

        String nextId = UUID.randomUUID().toString();
        String nextRaw = randomToken();
        int revoked = mapper.revokeIfActive(current.id(), nextId, now);
        if (revoked == 0) {
            mapper.revokeFamily(current.familyId(), now);
            throw new AccountExceptions.TokenReuseException();
        }
        LocalDateTime expiresAt = now.plus(TTL);
        mapper.insert(nextId, current.userId(), current.familyId(), hash(nextRaw),
                expiresAt, uaHash, ipHash, now);
        return new Rotation(current.userId(), nextRaw, expiresAt);
    }

    @Transactional
    public void revokeAll(long userId) {
        mapper.revokeAllByUser(userId, LocalDateTime.now(clock));
    }





    @Transactional
    public int purgeExpired(LocalDateTime now) {
        int total = 0;
        for (int batch = 0; batch < MAX_PURGE_BATCHES; batch++) {
            int deleted = mapper.deleteExpired(now, PURGE_BATCH_SIZE);
            total += deleted;
            if (deleted < PURGE_BATCH_SIZE) {
                break;
            }
        }
        return total;
    }

    private IssuedToken issueInFamily(long userId, String familyId, String uaHash, String ipHash) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime expiresAt = now.plus(TTL);
        String raw = randomToken();
        mapper.insert(UUID.randomUUID().toString(), userId, familyId, hash(raw),
                expiresAt, uaHash, ipHash, now);
        return new IssuedToken(raw, expiresAt);
    }

    static String hash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private String randomToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public record IssuedToken(String raw, LocalDateTime expiresAt) {
    }

    public record Rotation(long userId, String raw, LocalDateTime expiresAt) {
    }
}
