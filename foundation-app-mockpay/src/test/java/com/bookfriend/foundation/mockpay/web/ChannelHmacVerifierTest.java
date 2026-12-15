package com.bookfriend.foundation.mockpay.web;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.config.ChannelSecrets;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class ChannelHmacVerifierTest {

    private static final String SECRET = "unit-channel-secret-0123456789abcdef";
    private static final String CALLBACK_SECRET = "unit-callback-secret-0123456789abcdef";
    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-12-16T05:30:00Z"), ZoneOffset.UTC);
    private static final String TARGET = "/channel/payments";
    private static final String NONCE = "nonce-0123456789abcdef";
    private static final String TIMESTAMP = String.valueOf(Instant.now(CLOCK).getEpochSecond());
    private static final byte[] BODY = "{\"merchantPaymentNo\":\"PAY-1\"}".getBytes(StandardCharsets.UTF_8);

    private static ChannelHmacVerifier verifier(String secret) {
        ChannelProperties properties = new ChannelProperties();
        properties.setApiSecret(secret);
        properties.setCallbackSecret(CALLBACK_SECRET);
        properties.setMaxSkewSeconds(300);
        ChannelSecrets secrets = new ChannelSecrets(new MockEnvironment(), properties);
        return new ChannelHmacVerifier(secrets, properties, CLOCK);
    }

    private static String signature(String secret, String method, String target, String timestamp,
                                    String nonce, byte[] body) {
        return HmacSigner.sign(secret, method, target, timestamp, nonce, body);
    }

    @Test
    void acceptsValidPostSignature() {
        ChannelHmacVerifier verifier = verifier(SECRET);
        String signature = signature(SECRET, "POST", TARGET, TIMESTAMP, NONCE, BODY);
        assertThatCode(() -> verifier.verify("POST", TARGET, TIMESTAMP, NONCE, BODY, signature))
                .doesNotThrowAnyException();
    }

    @Test
    void acceptsValidGetWithEmptyBodyAndQueryTarget() {
        ChannelHmacVerifier verifier = verifier(SECRET);
        String target = "/channel/recon/payments?updatedAfterMillis=0&afterId=0&limit=100";
        String signature = signature(SECRET, "GET", target, TIMESTAMP, NONCE, new byte[0]);
        assertThatCode(() -> verifier.verify("GET", target, TIMESTAMP, NONCE, new byte[0], signature))
                .doesNotThrowAnyException();
        assertThatCode(() -> verifier.verify("GET", target, TIMESTAMP, NONCE, null, signature))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsTamperedSignatureTargetMethodAndBody() {
        ChannelHmacVerifier verifier = verifier(SECRET);
        String signature = signature(SECRET, "POST", TARGET, TIMESTAMP, NONCE, BODY);
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, TIMESTAMP, NONCE, BODY, "deadbeef"))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class)
                .hasMessageContaining("签名");
        assertThatThrownBy(() -> verifier.verify("POST", "/channel/refunds", TIMESTAMP, NONCE, BODY,
                signature))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class)
                .hasMessageContaining("签名");
        assertThatThrownBy(() -> verifier.verify("PUT", TARGET, TIMESTAMP, NONCE, BODY, signature))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class);
        byte[] tampered = "{\"merchantPaymentNo\":\"PAY-2\"}".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, TIMESTAMP, NONCE, tampered, signature))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class);
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, TIMESTAMP, NONCE, BODY,
                signature(SECRET, "POST", TARGET, TIMESTAMP, "another-nonce-0123456789", BODY)))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class);
    }

    @Test
    void rejectsSignatureFromDifferentSecret() {
        ChannelHmacVerifier verifier = verifier(SECRET);
        String signature = signature("another-secret-0123456789abcdef", "POST", TARGET, TIMESTAMP,
                NONCE, BODY);
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, TIMESTAMP, NONCE, BODY, signature))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class);
    }

    @Test
    void enforcesTimestampWindowInBothDirections() {
        ChannelHmacVerifier verifier = verifier(SECRET);
        long now = Instant.now(CLOCK).getEpochSecond();
        String withinPast = String.valueOf(now - 300);
        String withinFuture = String.valueOf(now + 300);
        String tooOld = String.valueOf(now - 301);
        String tooNew = String.valueOf(now + 301);
        assertThatCode(() -> verifier.verify("POST", TARGET, withinPast, NONCE, BODY,
                signature(SECRET, "POST", TARGET, withinPast, NONCE, BODY)))
                .doesNotThrowAnyException();
        assertThatCode(() -> verifier.verify("POST", TARGET, withinFuture, NONCE, BODY,
                signature(SECRET, "POST", TARGET, withinFuture, NONCE, BODY)))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, tooOld, NONCE, BODY,
                signature(SECRET, "POST", TARGET, tooOld, NONCE, BODY)))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class)
                .hasMessageContaining("时间戳");
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, tooNew, NONCE, BODY,
                signature(SECRET, "POST", TARGET, tooNew, NONCE, BODY)))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class)
                .hasMessageContaining("时间戳");
    }

    @Test
    void rejectsMalformedOrMissingHeaders() {
        ChannelHmacVerifier verifier = verifier(SECRET);
        String signature = signature(SECRET, "POST", TARGET, TIMESTAMP, NONCE, BODY);
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, null, NONCE, BODY, signature))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class)
                .hasMessageContaining("签名头");
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, TIMESTAMP, null, BODY, signature))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class);
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, TIMESTAMP, NONCE, BODY, null))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class);
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, TIMESTAMP, NONCE, BODY, " "))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class);
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, "abc", NONCE, BODY, signature))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class)
                .hasMessageContaining("时间戳");
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, "99999999999999999999999999", NONCE,
                BODY, signature))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class);
    }

    @Test
    void enforcesNonceLengthBounds() {
        ChannelHmacVerifier verifier = verifier(SECRET);
        String minNonce = "n".repeat(16);
        String maxNonce = "n".repeat(64);
        assertThatCode(() -> verifier.verify("POST", TARGET, TIMESTAMP, minNonce, BODY,
                signature(SECRET, "POST", TARGET, TIMESTAMP, minNonce, BODY)))
                .doesNotThrowAnyException();
        assertThatCode(() -> verifier.verify("POST", TARGET, TIMESTAMP, maxNonce, BODY,
                signature(SECRET, "POST", TARGET, TIMESTAMP, maxNonce, BODY)))
                .doesNotThrowAnyException();
        String tooShort = "n".repeat(15);
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, TIMESTAMP, tooShort, BODY,
                signature(SECRET, "POST", TARGET, TIMESTAMP, tooShort, BODY)))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class)
                .hasMessageContaining("nonce");
        String tooLong = "n".repeat(65);
        assertThatThrownBy(() -> verifier.verify("POST", TARGET, TIMESTAMP, tooLong, BODY,
                signature(SECRET, "POST", TARGET, TIMESTAMP, tooLong, BODY)))
                .isInstanceOf(ChannelHmacVerifier.InvalidSignatureException.class)
                .hasMessageContaining("nonce");
    }
}
