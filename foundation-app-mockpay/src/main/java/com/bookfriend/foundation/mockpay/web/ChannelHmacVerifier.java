package com.bookfriend.foundation.mockpay.web;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.config.ChannelSecrets;
import java.time.Clock;
import java.time.Instant;
import org.springframework.stereotype.Component;

@Component
public class ChannelHmacVerifier {

    private static final int MIN_NONCE_LENGTH = 16;
    private static final int MAX_NONCE_LENGTH = 64;

    private final String secret;
    private final long maxSkewSeconds;
    private final Clock clock;

    public ChannelHmacVerifier(ChannelSecrets secrets, ChannelProperties properties, Clock clock) {
        this.secret = secrets.apiSecret();
        this.maxSkewSeconds = Math.max(0L, properties.getMaxSkewSeconds());
        this.clock = clock;
    }

    public void verify(String method, String target, String timestamp, String nonce, byte[] body,
                       String signature) {
        if (timestamp == null || timestamp.isBlank() || nonce == null
                || signature == null || signature.isBlank()) {
            throw new InvalidSignatureException("渠道签名头缺失");
        }
        if (nonce.length() < MIN_NONCE_LENGTH || nonce.length() > MAX_NONCE_LENGTH) {
            throw new InvalidSignatureException("渠道 nonce 不合法");
        }
        long ts;
        try {
            ts = Long.parseLong(timestamp.trim());
        } catch (NumberFormatException error) {
            throw new InvalidSignatureException("渠道时间戳不合法");
        }
        long now = Instant.now(clock).getEpochSecond();
        long delta;
        try {
            delta = Math.subtractExact(now, ts);
        } catch (ArithmeticException overflow) {
            throw new InvalidSignatureException("渠道时间戳超出允许窗口");
        }
        if (delta > maxSkewSeconds || delta < -maxSkewSeconds) {
            throw new InvalidSignatureException("渠道时间戳超出允许窗口");
        }
        byte[] payload = body == null ? new byte[0] : body;
        if (!HmacSigner.verify(secret, method, target, timestamp, nonce, payload, signature)) {
            throw new InvalidSignatureException("渠道签名校验失败");
        }
    }

    public static class InvalidSignatureException extends RuntimeException {

        public InvalidSignatureException(String message) {
            super(message);
        }
    }
}
