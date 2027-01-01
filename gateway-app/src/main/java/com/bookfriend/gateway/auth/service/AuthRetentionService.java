package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.auth.mapper.DeviceCodeMapper;
import com.bookfriend.gateway.auth.mapper.PasswordResetCodeMapper;
import com.bookfriend.gateway.auth.mapper.RefreshTokenMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * AUTH-10: auth-table retention. Expired device codes are flipped to EXPIRED (so the status is
 * observable instead of a dead branch) and rows older than seven days past expiry are purged so
 * the auth tables do not grow without bound.
 */
@Service
public class AuthRetentionService {

    private static final Duration RETENTION = Duration.ofDays(7);

    private final DeviceCodeMapper deviceCodeMapper;
    private final RefreshTokenMapper refreshTokenMapper;
    private final PasswordResetCodeMapper passwordResetCodeMapper;
    private final Clock clock;

    public AuthRetentionService(
            DeviceCodeMapper deviceCodeMapper,
            RefreshTokenMapper refreshTokenMapper,
            PasswordResetCodeMapper passwordResetCodeMapper,
            Clock clock) {
        this.deviceCodeMapper = deviceCodeMapper;
        this.refreshTokenMapper = refreshTokenMapper;
        this.passwordResetCodeMapper = passwordResetCodeMapper;
        this.clock = clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public RetentionResult purge() {
        Instant now = clock.instant();
        Instant before = now.minus(RETENTION);
        int expiredDeviceCodes = deviceCodeMapper.markExpired(now);
        int deletedDeviceCodes = deviceCodeMapper.deleteStale(before);
        int deletedRefreshTokens = refreshTokenMapper.deleteStale(before);
        int deletedResetCodes = passwordResetCodeMapper.deleteStale(before);
        return new RetentionResult(expiredDeviceCodes, deletedDeviceCodes, deletedRefreshTokens, deletedResetCodes);
    }

    public record RetentionResult(
            int expiredDeviceCodes, int deletedDeviceCodes, int deletedRefreshTokens, int deletedResetCodes) {}
}
