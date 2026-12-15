package com.bookfriend.foundation.mockpay.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.config.ChannelSecrets;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

class ChannelHmacFilterTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SECRET = "unit-channel-secret-0123456789abcdef";
    private static final String CALLBACK_SECRET = "unit-callback-secret-0123456789abcdef";
    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-12-16T05:30:00Z"), ZoneOffset.UTC);
    private static final String TIMESTAMP = String.valueOf(Instant.now(CLOCK).getEpochSecond());
    private static final String NONCE = "nonce-0123456789abcdef";

    private static ChannelHmacFilter filter(boolean testMode, ChannelNonceStore store) {
        ChannelProperties properties = new ChannelProperties();
        properties.setApiSecret(SECRET);
        properties.setCallbackSecret(CALLBACK_SECRET);
        properties.setMaxSkewSeconds(300);
        properties.setTestMode(testMode);
        ChannelSecrets secrets = new ChannelSecrets(new MockEnvironment(), properties);
        ChannelHmacVerifier verifier = new ChannelHmacVerifier(secrets, properties, CLOCK);
        return new ChannelHmacFilter(verifier, store, JSON, testMode);
    }

    private static String sign(String method, String target, String body) {
        return HmacSigner.sign(SECRET, method, target, TIMESTAMP, NONCE,
                body.getBytes(StandardCharsets.UTF_8));
    }

    private static MockHttpServletRequest signedPost(String uri, String body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        request.addHeader(PaymentChannelProtocol.TS_HEADER, TIMESTAMP);
        request.addHeader(PaymentChannelProtocol.NONCE_HEADER, NONCE);
        request.addHeader(PaymentChannelProtocol.SIG_HEADER, sign("POST", uri, body));
        return request;
    }

    @Test
    void validRequestPassesAndBodyRemainsReadableDownstream() throws Exception {
        String body = "{\"result\":\"SUCCESS\"}";
        AtomicReference<String> capturedBody = new AtomicReference<>();
        AtomicBoolean chainCalled = new AtomicBoolean();
        AtomicInteger nonceCalls = new AtomicInteger();
        ChannelHmacFilter filter = filter(false, nonce -> {
            nonceCalls.incrementAndGet();
            return true;
        });
        MockHttpServletRequest request = signedPost("/channel/payments/MPAY-1/confirm", body);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            chainCalled.set(true);
            capturedBody.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        });
        assertThat(chainCalled).isTrue();
        assertThat(capturedBody.get()).isEqualTo(body);
        assertThat(nonceCalls.get()).isEqualTo(1);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void replayedNonceIsRejectedWith401Json() throws Exception {
        AtomicInteger nonceCalls = new AtomicInteger();
        ChannelHmacFilter filter = filter(false, nonce -> nonceCalls.incrementAndGet() == 1);
        String body = "{\"result\":\"SUCCESS\"}";
        MockHttpServletRequest first = signedPost("/channel/payments/MPAY-1/confirm", body);
        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        AtomicInteger chainCalls = new AtomicInteger();
        filter.doFilter(first, firstResponse, (req, res) -> chainCalls.incrementAndGet());
        MockHttpServletRequest second = signedPost("/channel/payments/MPAY-1/confirm", body);
        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        filter.doFilter(second, secondResponse, (req, res) -> chainCalls.incrementAndGet());

        assertThat(chainCalls.get()).isEqualTo(1);
        assertThat(secondResponse.getStatus()).isEqualTo(401);
        assertThat(secondResponse.getContentType()).contains("application/json");
        String error = secondResponse.getContentAsString();
        assertThat(JSON.readTree(error).path("code").asString()).isEqualTo("UNAUTHORIZED");
        assertThat(JSON.readTree(error).path("message").asString()).contains("nonce");
        assertThat(nonceCalls.get()).isEqualTo(2);
    }

    @Test
    void invalidSignatureIsRejectedWithoutRegisteringNonce() throws Exception {
        AtomicInteger nonceCalls = new AtomicInteger();
        ChannelHmacFilter filter = filter(false, nonce -> {
            nonceCalls.incrementAndGet();
            return true;
        });
        MockHttpServletRequest request = signedPost("/channel/payments/MPAY-1/confirm",
                "{\"result\":\"SUCCESS\"}");
        request.removeHeader(PaymentChannelProtocol.SIG_HEADER);
        request.addHeader(PaymentChannelProtocol.SIG_HEADER, "0".repeat(64));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainCalled = new AtomicBoolean();
        filter.doFilter(request, response, (req, res) -> chainCalled.set(true));

        assertThat(chainCalled).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(nonceCalls.get()).isZero();
        assertThat(JSON.readTree(response.getContentAsString()).path("code").asString())
                .isEqualTo("UNAUTHORIZED");
    }

    @Test
    void staleTimestampAndMissingHeadersAreRejected() throws Exception {
        ChannelHmacFilter filter = filter(false, nonce -> true);
        String body = "{}";
        MockHttpServletRequest stale = signedPost("/channel/payments/MPAY-1/confirm", body);
        String oldTimestamp = String.valueOf(Instant.now(CLOCK).getEpochSecond() - 1000);
        stale.removeHeader(PaymentChannelProtocol.TS_HEADER);
        stale.addHeader(PaymentChannelProtocol.TS_HEADER, oldTimestamp);
        stale.removeHeader(PaymentChannelProtocol.SIG_HEADER);
        stale.addHeader(PaymentChannelProtocol.SIG_HEADER,
                HmacSigner.sign(SECRET, "POST", "/channel/payments/MPAY-1/confirm", oldTimestamp,
                        NONCE, body.getBytes(StandardCharsets.UTF_8)));
        MockHttpServletResponse staleResponse = new MockHttpServletResponse();
        filter.doFilter(stale, staleResponse, (req, res) -> {
            throw new AssertionError("chain must not be called");
        });
        assertThat(staleResponse.getStatus()).isEqualTo(401);

        MockHttpServletRequest unsigned = new MockHttpServletRequest("POST",
                "/channel/payments/MPAY-1/confirm");
        unsigned.setContent(body.getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse unsignedResponse = new MockHttpServletResponse();
        filter.doFilter(unsigned, unsignedResponse, (req, res) -> {
            throw new AssertionError("chain must not be called");
        });
        assertThat(unsignedResponse.getStatus()).isEqualTo(401);
    }

    @Test
    void nonceStoreFailureReturns503() throws Exception {
        ChannelHmacFilter filter = filter(false, nonce -> {
            throw new IllegalStateException("database down");
        });
        MockHttpServletRequest request = signedPost("/channel/payments/MPAY-1/confirm",
                "{\"result\":\"SUCCESS\"}");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            throw new AssertionError("chain must not be called");
        });
        assertThat(response.getStatus()).isEqualTo(503);
        String error = response.getContentAsString();
        assertThat(JSON.readTree(error).path("code").asString()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(JSON.readTree(error).path("message").asString()).contains("nonce");
    }

    @Test
    void getRequestWithQueryStringUsesRawTargetAndEmptyBody() throws Exception {
        AtomicBoolean chainCalled = new AtomicBoolean();
        ChannelHmacFilter filter = filter(false, nonce -> true);
        String target = "/channel/recon/payments?updatedAfterMillis=0&afterId=0&limit=100";
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/channel/recon/payments");
        request.setQueryString("updatedAfterMillis=0&afterId=0&limit=100");
        request.addHeader(PaymentChannelProtocol.TS_HEADER, TIMESTAMP);
        request.addHeader(PaymentChannelProtocol.NONCE_HEADER, NONCE);
        request.addHeader(PaymentChannelProtocol.SIG_HEADER, sign("GET", target, ""));
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> chainCalled.set(true));
        assertThat(chainCalled).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void tamperedBodyIsRejected() throws Exception {
        ChannelHmacFilter filter = filter(false, nonce -> true);
        String signedBody = "{\"result\":\"SUCCESS\"}";
        MockHttpServletRequest request = signedPost("/channel/payments/MPAY-1/confirm", signedBody);
        request.setContent("{\"result\":\"FAILED\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            throw new AssertionError("chain must not be called");
        });
        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void testControlPathIsSkippedWhenTestModeDisabled() throws Exception {
        AtomicBoolean chainCalled = new AtomicBoolean();
        AtomicInteger nonceCalls = new AtomicInteger();
        ChannelHmacFilter filter = filter(false, nonce -> {
            nonceCalls.incrementAndGet();
            return true;
        });
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/channel/test/control");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            chainCalled.set(true);
            ((MockHttpServletResponse) res).setStatus(404);
        });
        assertThat(chainCalled).isTrue();
        assertThat(nonceCalls.get()).isZero();

        AtomicBoolean encodedChainCalled = new AtomicBoolean();
        MockHttpServletRequest encoded = new MockHttpServletRequest("GET",
                "/channel/%74est/control");
        filter.doFilter(encoded, new MockHttpServletResponse(), (req, res) -> {
            encodedChainCalled.set(true);
            ((MockHttpServletResponse) res).setStatus(404);
        });
        assertThat(encodedChainCalled).isTrue();
    }

    @Test
    void testControlPathRequiresHmacWhenTestModeEnabled() throws Exception {
        ChannelHmacFilter filter = filter(true, nonce -> true);
        MockHttpServletRequest unsigned = new MockHttpServletRequest("GET", "/channel/test/control");
        MockHttpServletResponse unsignedResponse = new MockHttpServletResponse();
        filter.doFilter(unsigned, unsignedResponse, (req, res) -> {
            throw new AssertionError("chain must not be called");
        });
        assertThat(unsignedResponse.getStatus()).isEqualTo(401);

        String target = "/channel/test/control";
        MockHttpServletRequest signed = new MockHttpServletRequest("GET", target);
        signed.addHeader(PaymentChannelProtocol.TS_HEADER, TIMESTAMP);
        signed.addHeader(PaymentChannelProtocol.NONCE_HEADER, NONCE);
        signed.addHeader(PaymentChannelProtocol.SIG_HEADER, sign("GET", target, ""));
        AtomicBoolean chainCalled = new AtomicBoolean();
        filter.doFilter(signed, new MockHttpServletResponse(), (req, res) -> chainCalled.set(true));
        assertThat(chainCalled).isTrue();
    }

    @Test
    void nonChannelPathsAreNotFiltered() throws Exception {
        ChannelHmacFilter filter = filter(true, nonce -> {
            throw new AssertionError("nonce must not be checked");
        });
        for (String path : new String[]{"/actuator/health", "/actuator/health/readiness",
                "/actuator/prometheus", "/mockpay/cashier/MPAY-1", "/unknown"}) {
            AtomicBoolean chainCalled = new AtomicBoolean();
            MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
            filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
                chainCalled.set(true);
                ((MockHttpServletResponse) res).setStatus(path.startsWith("/actuator") ? 200 : 404);
            });
            assertThat(chainCalled).as(path).isTrue();
        }
    }
}
