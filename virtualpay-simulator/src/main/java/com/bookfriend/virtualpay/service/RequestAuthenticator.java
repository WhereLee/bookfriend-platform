package com.bookfriend.virtualpay.service;

import com.bookfriend.virtualpay.config.VirtualPayProperties;
import com.bookfriend.virtualpay.crypto.Rsa2Signer;
import com.bookfriend.virtualpay.repo.AppRepository;
import com.bookfriend.virtualpay.repo.NonceRepository;
import com.bookfriend.virtualpay.web.VpApiException;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Verifies signed merchant requests: app status, kid lookup, RSA2 signature, timestamp window and
 * one-time nonce (in that order; the nonce is only burnt after the signature is valid).
 */
@Service
public class RequestAuthenticator {

    private static final String SIGN_TYPE_RSA2 = "RSA2";

    private final VirtualPayProperties properties;
    private final AppRepository appRepository;
    private final NonceRepository nonceRepository;
    private final KeyMaterialService keyMaterialService;
    private final Clock clock;

    public RequestAuthenticator(
            VirtualPayProperties properties,
            AppRepository appRepository,
            NonceRepository nonceRepository,
            KeyMaterialService keyMaterialService,
            Clock clock) {
        this.properties = properties;
        this.appRepository = appRepository;
        this.nonceRepository = nonceRepository;
        this.keyMaterialService = keyMaterialService;
        this.clock = clock;
    }

    /** Returns the verified app id and stringified parameters. */
    public VerifiedRequest verify(Map<String, ?> rawParams) {
        Map<String, String> params = stringify(rawParams);
        String appId = required(params, "appId");
        String kid = required(params, "kid");
        String timestampRaw = required(params, "timestamp");
        String nonce = required(params, "nonce");
        String signature = required(params, "sign");
        String signType = params.get("sign_type");
        if (signType != null && !SIGN_TYPE_RSA2.equals(signType)) {
            throw new VpApiException("UNSUPPORTED_SIGN_TYPE", HttpStatus.BAD_REQUEST, "仅支持 RSA2 签名");
        }
        AppRepository.AppRecord app = appRepository
                .findApp(appId)
                .orElseThrow(() -> new VpApiException("APP_NOT_FOUND", HttpStatus.UNAUTHORIZED, "商户不存在"));
        if (!"ACTIVE".equals(app.status())) {
            throw new VpApiException("APP_DISABLED", HttpStatus.FORBIDDEN, "商户已停用");
        }
        PublicKey publicKey = keyMaterialService
                .merchantPublicKey(appId, kid)
                .orElseThrow(() -> new VpApiException("KID_NOT_FOUND", HttpStatus.UNAUTHORIZED, "签名密钥不存在"));
        String canonical = Rsa2Signer.canonicalString(params);
        if (!Rsa2Signer.verify(canonical, signature, publicKey)) {
            throw new VpApiException("SIGNATURE_INVALID", HttpStatus.UNAUTHORIZED, "签名校验失败");
        }
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampRaw);
        } catch (NumberFormatException e) {
            throw new VpApiException("SIGNATURE_INVALID", HttpStatus.UNAUTHORIZED, "时间戳不合法");
        }
        Instant now = clock.instant();
        long skewMs = properties.getAuth().getTimestampSkewSeconds() * 1000L;
        if (Math.abs(now.toEpochMilli() - timestamp) > skewMs) {
            throw new VpApiException("SIGNATURE_EXPIRED", HttpStatus.UNAUTHORIZED, "请求已过期");
        }
        if (!nonceRepository.insertIfAbsent(appId, nonce, now)) {
            throw new VpApiException("REPLAY_DETECTED", HttpStatus.UNAUTHORIZED, "重复的随机串");
        }
        Instant nonceCutoff = now.minusSeconds(properties.getAuth().getNonceTtlSeconds());
        nonceRepository.deleteOlderThan(nonceCutoff);
        return new VerifiedRequest(app, params);
    }

    private static Map<String, String> stringify(Map<String, ?> raw) {
        Map<String, String> params = new LinkedHashMap<>();
        if (raw == null) {
            return params;
        }
        for (Map.Entry<String, ?> entry : new TreeMap<>(raw).entrySet()) {
            Object value = entry.getValue();
            if (value == null) {
                continue;
            }
            if (value instanceof Map<?, ?> || value instanceof Iterable<?>) {
                throw new VpApiException("INVALID_PARAM", HttpStatus.BAD_REQUEST, "参数不能是嵌套结构: " + entry.getKey());
            }
            params.put(entry.getKey(), String.valueOf(value));
        }
        return params;
    }

    private static String required(Map<String, String> params, String name) {
        String value = params.get(name);
        if (value == null || value.isBlank()) {
            throw new VpApiException("MISSING_PARAM", HttpStatus.BAD_REQUEST, "缺少参数: " + name);
        }
        return value;
    }

    /** Verified merchant request: the app row plus all signed parameters as strings. */
    public record VerifiedRequest(AppRepository.AppRecord app, Map<String, String> params) {}
}
