package com.bookfriend.gateway.auth.service;

import com.bookfriend.gateway.auth.config.AuthProperties;
import com.bookfriend.gateway.auth.mapper.DeviceCodeMapper;
import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.DeviceCodeRow;
import com.bookfriend.gateway.auth.model.DeviceStartResult;
import com.bookfriend.gateway.auth.model.IssuedTokens;
import com.bookfriend.gateway.auth.model.SessionResult;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import net.logstash.logback.argument.StructuredArguments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Device authorization flow (RFC 8628 style): the client receives a long {@code deviceCode} plus a
 * short human {@code userCode}; the signed-in reader approves the user code in a browser, then the
 * client exchanges the device code once for tokens.
 */
@Service
public class DeviceCodeService {

    private static final Logger log = LoggerFactory.getLogger(DeviceCodeService.class);
    private static final String DEVICE_CODE_PREFIX = "dc_";
    private static final String USER_CODE_ALPHABET = "BCDFGHJKLMNPQRSTVWXYZ23456789";
    private static final int USER_CODE_LENGTH = 8;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_USER_CODE_ATTEMPTS = 5;

    private final DeviceCodeMapper deviceCodeMapper;
    private final UserMapper userMapper;
    private final RefreshTokenService refreshTokenService;
    private final AuthProperties properties;
    private final Clock clock;
    private final TransactionTemplate pollRecorder;

    public DeviceCodeService(
            DeviceCodeMapper deviceCodeMapper,
            UserMapper userMapper,
            RefreshTokenService refreshTokenService,
            AuthProperties properties,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.deviceCodeMapper = deviceCodeMapper;
        this.userMapper = userMapper;
        this.refreshTokenService = refreshTokenService;
        this.properties = properties;
        this.clock = clock;
        // Poll timestamps must survive the AUTHORIZATION_PENDING / slow_down rollbacks below.
        this.pollRecorder = new TransactionTemplate(transactionManager);
        this.pollRecorder.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional(rollbackFor = Exception.class)
    public DeviceStartResult start(String rawClientName) {
        AuthProperties.DeviceCode config = properties.getDeviceCode();
        Instant now = clock.instant();
        String clientName = rawClientName.trim();
        String rawDeviceCode = DEVICE_CODE_PREFIX + Tokens.randomBase64Url(32);
        DeviceCodeRow row = new DeviceCodeRow();
        row.setDeviceCodeHash(Tokens.sha256Hex(rawDeviceCode));
        row.setClientName(clientName);
        row.setStatus("PENDING");
        row.setIntervalS(config.getPollIntervalSeconds());
        row.setExpiresAt(now.plusSeconds(config.getTtlSeconds()));
        row.setCreatedAt(now);
        for (int attempt = 1; ; attempt++) {
            String userCode = generateUserCode();
            row.setUserCode(userCode);
            try {
                deviceCodeMapper.insert(row);
                return new DeviceStartResult(
                        rawDeviceCode,
                        formatUserCode(userCode),
                        config.getVerificationUri(),
                        config.getPollIntervalSeconds(),
                        config.getTtlSeconds());
            } catch (DuplicateKeyException e) {
                if (attempt >= MAX_USER_CODE_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void approve(long userId, String rawUserCode) {
        Instant now = clock.instant();
        String userCode = normalizeUserCode(rawUserCode);
        int approved = deviceCodeMapper.approve(userCode, userId, now);
        if (approved == 0) {
            DeviceCodeRow existing = deviceCodeMapper.selectByUserCode(userCode);
            if (existing != null
                    && "PENDING".equals(existing.getStatus())
                    && !existing.getExpiresAt().isAfter(now)) {
                throw new ApiException(ErrorCode.DEVICE_CODE_EXPIRED);
            }
            throw new ApiException(ErrorCode.DEVICE_CODE_INVALID, "配对码无效或已使用");
        }
        log.info(
                "device authorized by reader",
                StructuredArguments.kv("event", "device_authorized"),
                StructuredArguments.kv("outcome", "ok"),
                StructuredArguments.kv("userId", userId));
    }

    @Transactional(rollbackFor = Exception.class)
    public SessionResult pollToken(String rawDeviceCode) {
        String deviceCodeHash = Tokens.sha256Hex(rawDeviceCode);
        DeviceCodeRow row = deviceCodeMapper.selectByDeviceCodeHash(deviceCodeHash);
        if (row == null) {
            throw new ApiException(ErrorCode.DEVICE_CODE_INVALID, "设备码无效");
        }
        Instant now = clock.instant();
        boolean expired = !row.getExpiresAt().isAfter(now);
        // RFC 8628 slow_down: while waiting for approval, a poll that arrives before the interval
        // the server advertised is answered with 429 RATE_LIMITED (message starts with slow_down);
        // the client adds 5s to its interval instead of treating it as a hard failure. Approved /
        // expired / consumed codes are never gated so a just-approved device exchanges immediately.
        if ("PENDING".equals(row.getStatus())
                && row.getLastPolledAt() != null
                && now.isBefore(row.getLastPolledAt().plusSeconds(row.getIntervalS()))) {
            throw new ApiException(ErrorCode.RATE_LIMITED, "slow_down: 请按 intervalS=" + row.getIntervalS() + " 秒的间隔轮询");
        }
        pollRecorder.executeWithoutResult(status -> deviceCodeMapper.markPolled(deviceCodeHash, now));
        switch (row.getStatus()) {
            case "PENDING" -> {
                if (expired) {
                    throw new ApiException(ErrorCode.DEVICE_CODE_EXPIRED);
                }
                throw new ApiException(ErrorCode.AUTHORIZATION_PENDING);
            }
            case "APPROVED" -> {
                if (expired) {
                    throw new ApiException(ErrorCode.DEVICE_CODE_EXPIRED);
                }
                int consumed = deviceCodeMapper.consume(deviceCodeHash, now);
                if (consumed == 0) {
                    throw new ApiException(ErrorCode.DEVICE_CODE_INVALID, "设备码已使用");
                }
                UserRow user = row.getUserId() == null ? null : userMapper.selectById(row.getUserId());
                if (user == null || !"ACTIVE".equals(user.getStatus())) {
                    throw new ApiException(ErrorCode.TOKEN_REVOKED, "账号不可用");
                }
                IssuedTokens tokens = refreshTokenService.startFamily(user, row.getClientName(), null);
                log.info(
                        "device token issued",
                        StructuredArguments.kv("event", "device_token_issued"),
                        StructuredArguments.kv("outcome", "ok"),
                        StructuredArguments.kv("userId", user.getId()));
                return new SessionResult(user.getId(), user.getEmail(), user.getRole(), tokens);
            }
            case "EXPIRED" -> throw new ApiException(ErrorCode.DEVICE_CODE_EXPIRED);
            default -> throw new ApiException(ErrorCode.DEVICE_CODE_INVALID, "设备码已使用");
        }
    }

    static String normalizeUserCode(String rawUserCode) {
        if (rawUserCode == null) {
            return "";
        }
        return rawUserCode
                .toUpperCase(Locale.ROOT)
                .replace("-", "")
                .replace(" ", "")
                .trim();
    }

    private static String generateUserCode() {
        StringBuilder builder = new StringBuilder(USER_CODE_LENGTH);
        for (int i = 0; i < USER_CODE_LENGTH; i++) {
            builder.append(USER_CODE_ALPHABET.charAt(RANDOM.nextInt(USER_CODE_ALPHABET.length())));
        }
        return builder.toString();
    }

    private static String formatUserCode(String code) {
        return code.substring(0, 4) + "-" + code.substring(4);
    }
}
