package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.security.DevSecrets;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class MockPaymentCallbackVerifier {

    public static final String TS_HEADER = "X-Payment-Timestamp";
    public static final String NONCE_HEADER = "X-Payment-Nonce";
    public static final String SIG_HEADER = "X-Payment-Signature";

    private final String secret;
    private final long maxSkewSeconds;
    private final Clock clock;
    private final Map<String, Long> nonces = new ConcurrentHashMap<>();

    public MockPaymentCallbackVerifier(
            @Value("${bookfriend.payment.mock-callback.secret:}") String secret,
            @Value("${bookfriend.payment.mock-callback.max-skew-seconds:300}") long maxSkewSeconds,
            Environment environment, Clock clock) {
        if (environment.matchesProfiles("prod") && DevSecrets.isPlaceholder(secret)) {
            throw new IllegalStateException(
                    "生产环境必须设置 BOOKFRIEND_PAYMENT_CALLBACK_SECRET，禁止使用空白或开发占位值");
        }
        this.secret = secret == null ? "" : secret;
        this.maxSkewSeconds = maxSkewSeconds;
        this.clock = clock;
    }

    public void verify(String method, String target, String timestamp, String nonce,
                       byte[] body, String signature) {
        if (timestamp == null || timestamp.isBlank()
                || nonce == null || nonce.length() < 16
                || signature == null || signature.isBlank()) {
            throw new PaymentExceptions.InvalidCallbackSignatureException("回调签名头缺失");
        }
        long ts;
        try {
            ts = Long.parseLong(timestamp.trim());
        } catch (NumberFormatException error) {
            throw new PaymentExceptions.InvalidCallbackSignatureException("回调时间戳不合法");
        }
        if (Math.abs(Instant.now(clock).getEpochSecond() - ts) > maxSkewSeconds) {
            throw new PaymentExceptions.InvalidCallbackSignatureException("回调时间戳超出允许窗口");
        }
        if (!HmacSigner.verify(secret, method, target, timestamp, nonce, body, signature)) {
            throw new PaymentExceptions.InvalidCallbackSignatureException("回调签名校验失败");
        }
        if (!registerNonce(nonce)) {
            throw new PaymentExceptions.InvalidCallbackSignatureException("回调 nonce 重放");
        }
    }

    private boolean registerNonce(String nonce) {
        long now = Instant.now(clock).getEpochSecond();
        if (nonces.size() > 10_000) {
            nonces.entrySet().removeIf(entry -> now - entry.getValue() > maxSkewSeconds * 2);
        }
        return nonces.putIfAbsent(nonce, now) == null;
    }
}
