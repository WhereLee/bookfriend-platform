package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.auth.mapper.DeviceCodeMapper;
import com.bookfriend.gateway.auth.mapper.UserMapper;
import java.time.Instant;
import org.springframework.stereotype.Service;

/**
 * Single place that invalidates every outstanding credential of an account: bumps the access-token
 * version, revokes all refresh-token families, revokes every {@code sk-bf-} service token and voids
 * approved-but-unexchanged device codes. Called on password change/reset, OPS reset and status change.
 */
@Service
public class CredentialRevocationService {

    private final UserMapper userMapper;
    private final RefreshTokenService refreshTokenService;
    private final ServiceTokenService serviceTokenService;
    private final DeviceCodeMapper deviceCodeMapper;

    public CredentialRevocationService(
            UserMapper userMapper,
            RefreshTokenService refreshTokenService,
            ServiceTokenService serviceTokenService,
            DeviceCodeMapper deviceCodeMapper) {
        this.userMapper = userMapper;
        this.refreshTokenService = refreshTokenService;
        this.serviceTokenService = serviceTokenService;
        this.deviceCodeMapper = deviceCodeMapper;
    }

    public void revokeAll(long userId, Instant now) {
        userMapper.bumpTokenVersion(userId, now);
        refreshTokenService.revokeAllForUser(userId);
        serviceTokenService.revokeAllForUser(userId);
        deviceCodeMapper.revokeApprovedByUser(userId, now);
    }
}
