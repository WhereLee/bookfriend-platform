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
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"),
            ZoneOffset.UTC);
    private static final long NOW = Instant.now(CLOCK).getEpochSecond();

    @Test
    void acceptsValidSignatureWithoutTrackingNonceState() {
        MockPaymentCallbackVerifier verifier = verifier(SECRET, 300);
        byte[] body = "{\"paymentNo\":\"PAY-1\"}".getBytes(StandardCharsets.UTF_8);
        String timestamp = String.valueOf(NOW);
        String nonce = "nonce-0123456789abcdef";
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, body);

        assertDoesNotThrow(() -> verifier.verify("POST", TARGET, timestamp, nonce, body, signature));
        assertDoesNotThrow(() -> verifier.verify("POST", TARGET, timestamp, nonce, body, signature));
    }

    @Test
    void rejectsBadSignatureAndTamperedBody() {
        MockPaymentCallbackVerifier verifier = verifier(SECRET, 300);
        byte[] body = "{\"paymentNo\":\"PAY-1\"}".getBytes(StandardCharsets.UTF_8);
        String timestamp = String.valueOf(NOW);
        String nonce = "nonce-0123456789abcdef";
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, body);

        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, timestamp, nonce, body, "wrong"));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, timestamp, nonce,
                        "{\"paymentNo\":\"PAY-2\"}".getBytes(StandardCharsets.UTF_8), signature));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, timestamp, nonce, body,
                        HmacSigner.sign("other-secret", "POST", TARGET, timestamp, nonce, body)));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", "/api/payments/mock/other", timestamp, nonce, body,
                        signature));
    }

    @Test
    void enforcesTimestampWindowAroundClock() {
        MockPaymentCallbackVerifier verifier = verifier(SECRET, 300);
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";

        String atLowerBound = String.valueOf(NOW - 300);
        assertDoesNotThrow(() -> verifier.verify("POST", TARGET, atLowerBound, nonce, body,
                HmacSigner.sign(SECRET, "POST", TARGET, atLowerBound, nonce, body)));
        String beforeLowerBound = String.valueOf(NOW - 301);
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, beforeLowerBound, nonce, body,
                        HmacSigner.sign(SECRET, "POST", TARGET, beforeLowerBound, nonce, body)));
        String atUpperBound = String.valueOf(NOW + 300);
        assertDoesNotThrow(() -> verifier.verify("POST", TARGET, atUpperBound, nonce, body,
                HmacSigner.sign(SECRET, "POST", TARGET, atUpperBound, nonce, body)));
        String afterUpperBound = String.valueOf(NOW + 301);
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, afterUpperBound, nonce, body,
                        HmacSigner.sign(SECRET, "POST", TARGET, afterUpperBound, nonce, body)));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, "not-a-number", nonce, body, "sig"));
    }

    @Test
    void rejectsMissingHeadersAndInvalidNonce() {
        MockPaymentCallbackVerifier verifier = verifier(SECRET, 300);
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        String timestamp = String.valueOf(NOW);
        String nonce = "nonce-0123456789abcdef";
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, body);

        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, timestamp, nonce, body, null));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, null, nonce, body, signature));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, timestamp, null, body, signature));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, timestamp, "short", body, signature));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> verifier.verify("POST", TARGET, timestamp, "n".repeat(65), body, signature));
    }

    @Test
    void prodRejectsDevPlaceholderSecret() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThrows(IllegalStateException.class,
                () -> new MockPaymentCallbackVerifier("dev-only-payment-callback-secret",
                        300, prod, CLOCK));
        assertThrows(IllegalStateException.class,
                () -> new MockPaymentCallbackVerifier("", 300, prod, CLOCK));
        assertDoesNotThrow(() -> new MockPaymentCallbackVerifier(SECRET, 300, prod, CLOCK));
    }

    private static MockPaymentCallbackVerifier verifier(String secret, long maxSkewSeconds) {
        return new MockPaymentCallbackVerifier(secret, maxSkewSeconds, new MockEnvironment(), CLOCK);
    }
}
