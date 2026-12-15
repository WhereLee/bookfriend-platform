package com.bookfriend.foundation.core.payment;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class MockPaymentCallbackVerifierTest {

    private static final String SECRET = "unit-test-payment-callback-secret";
    private static final String TARGET = "/api/payments/mock/callback";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void acceptsValidSignatureOnceAndRejectsNonceReplay() {
        MockPaymentCallbackVerifier verifier = verifier(SECRET);
        byte[] body = "{\"paymentNo\":\"PAY-1\"}".getBytes(StandardCharsets.UTF_8);
        String timestamp = String.valueOf(Instant.now(CLOCK).getEpochSecond());
        String nonce = "nonce-0123456789abcdef";
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, body);

        assertDoesNotThrow(() -> verifier.verify("POST", TARGET, timestamp, nonce, body, signature));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, timestamp, nonce, body, signature));
    }

    @Test
    void rejectsBadSignatureStaleTimestampAndMissingHeaders() {
        MockPaymentCallbackVerifier verifier = verifier(SECRET);
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        String timestamp = String.valueOf(Instant.now(CLOCK).getEpochSecond());
        String nonce = "nonce-0123456789abcdef";
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, body);

        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, timestamp, nonce, body, "wrong"));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, "0", nonce, body, signature));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, timestamp, "short", body, signature));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, timestamp, nonce, body, null));
    }

    @Test
    void prodRejectsDevPlaceholderSecret() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThrows(IllegalStateException.class,
                () -> new MockPaymentCallbackVerifier("dev-only-payment-callback-secret",
                        300, prod, CLOCK));
        assertDoesNotThrow(() -> new MockPaymentCallbackVerifier(SECRET, 300, prod, CLOCK));
    }

    private static MockPaymentCallbackVerifier verifier(String secret) {
        return new MockPaymentCallbackVerifier(secret, 300, new MockEnvironment(), CLOCK);
    }
}
