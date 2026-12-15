package com.bookfriend.foundation.core.payment;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.common.security.DevSecrets;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import java.time.Clock;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class MockPaymentCallbackVerifier {

    public static final String TS_HEADER = PaymentChannelProtocol.TS_HEADER;
    public static final String NONCE_HEADER = PaymentChannelProtocol.NONCE_HEADER;
    public static final String SIG_HEADER = PaymentChannelProtocol.SIG_HEADER;

    private static final int MIN_NONCE_LENGTH = 16;
    private static final int MAX_NONCE_LENGTH = 64;

    private final String secret;
    private final long maxSkewSeconds;
    private final Clock clock;

    public MockPaymentCallbackVerifier(
            @Value("${bookfriend.payment.mock-callback.secret:}") String secret,
            @Value("${bookfriend.payment.mock-callback.max-skew-seconds:300}") long maxSkewSeconds,
            Environment environment, Clock clock) {
        if (environment.matchesProfiles("prod") && DevSecrets.isPlaceholder(secret)) {
            throw new IllegalStateException(
                    "生产环境必须设置 BOOKFRIEND_PAYMENT_CALLBACK_SECRET，禁止使用空白或开发占位值");
        }
        this.secret = secret == null ? "" : secret;
        this.maxSkewSeconds = Math.max(0L, maxSkewSeconds);
        this.clock = clock;
    }

    public void verify(String method, String target, String timestamp, String nonce,
                       byte[] body, String signature) {
        if (timestamp == null || timestamp.isBlank()
                || nonce == null || nonce.isBlank()
                || signature == null || signature.isBlank()) {
            throw new PaymentExceptions.InvalidCallbackSignatureException("回调签名头缺失");
        }
        if (nonce.length() < MIN_NONCE_LENGTH || nonce.length() > MAX_NONCE_LENGTH) {
            throw new PaymentExceptions.InvalidCallbackSignatureException("回调 nonce 不合法");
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
        byte[] payload = body == null ? new byte[0] : body;
        if (!HmacSigner.verify(secret, method, target, timestamp, nonce, payload, signature)) {
            throw new PaymentExceptions.InvalidCallbackSignatureException("回调签名校验失败");
        }
    }
}
