package com.bookfriend.foundation.core.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.foundation.common.HmacSigner;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;






class InternalHmacFilterProfileTest {

    private static MockEnvironment env(String... profiles) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profiles);
        return environment;
    }

    private static MockHttpServletRequest internalRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/internal/books/7");
        request.setRequestURI("/internal/books/7");
        request.addHeader("X-Request-Id", "g0j-core-test");
        return request;
    }

    private static boolean passes(MockEnvironment environment, String secret) throws Exception {
        InternalHmacFilter filter = new InternalHmacFilter(secret, environment);
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(internalRequest(), new MockHttpServletResponse(), chain);
        return chain.getRequest() != null;
    }

    @Test
    void localProfileWithBlankSecretPassesThrough() throws Exception {
        assertThat(passes(env("local"), "")).isTrue();
    }

    @Test
    void defaultProfileWithBlankSecretRejectsInternal() throws Exception {
        InternalHmacFilter filter = new InternalHmacFilter("", env());
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(internalRequest(), response, chain);
        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString())
                .contains("\"code\":\"UNAUTHORIZED\"")
                .contains("local profile")
                .contains("g0j-core-test");
    }

    @Test
    void nonProdNonLocalProfileWithBlankSecretRejectsInternal() throws Exception {
        assertThat(passes(env("dev"), "")).isFalse();
        assertThat(passes(env("staging"), "")).isFalse();
    }

    @Test
    void blankSecretDoesNotBlockNonInternalPaths() throws Exception {
        InternalHmacFilter filter = new InternalHmacFilter("", env());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/catalog/books");
        request.setRequestURI("/api/catalog/books");
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void devPlaceholderSecretKeepsEnforcementOutsideProd() throws Exception {

        assertThat(passes(env("dev"), "dev-secret")).isFalse();
    }

    @Test
    void uppercasePlaceholderStillEnforcesOutsideProd() throws Exception {

        assertThat(passes(env("dev"), "DEV-SECRET")).isFalse();
        assertThat(passes(env("local"), "Change-Me")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "dev-secret", "change-me", "dev-only-local-0123",
            "DEV-SECRET", "Change-Me", "DEV-ONLY-local-0123", "  DeV-OnLy-0123  "})
    void prodRejectsKnownDevPlaceholders(String secret) {
        assertThatThrownBy(() -> new InternalHmacFilter(secret, env("prod")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BOOKFRIEND_INTERNAL_AUTH_SECRET")
                .hasMessageContaining("dev-secret");
    }

    @Test
    void nonceStoreFailuresReturnServiceUnavailableInsteadOfPassingRequest() throws Exception {
        String secret = "prod-secret-0123456789abcdef0123456789abcdef";
        InternalHmacFilter filter = new InternalHmacFilter(secret, env("prod"), nonce -> {
            throw new IllegalStateException("nonce db unavailable");
        });
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        String target = "/internal/books/7";
        MockHttpServletRequest request = internalRequest();
        request.setMethod("GET");
        request.addHeader(InternalHmacFilter.TS_HEADER, timestamp);
        request.addHeader(InternalHmacFilter.NONCE_HEADER, nonce);
        request.addHeader(InternalHmacFilter.SIG_HEADER,
                HmacSigner.sign(secret, "GET", target, timestamp, nonce, new byte[0]));
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("SERVICE_UNAVAILABLE");
    }

    @Test
    void invalidSignatureDoesNotTouchNonceStore() throws Exception {
        String secret = "prod-secret-0123456789abcdef0123456789abcdef";
        AtomicInteger registrations = new AtomicInteger();
        InternalHmacFilter filter = new InternalHmacFilter(secret, env("prod"), nonce -> {
            registrations.incrementAndGet();
            return true;
        });
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        MockHttpServletRequest request = internalRequest();
        request.addHeader(InternalHmacFilter.TS_HEADER, timestamp);
        request.addHeader(InternalHmacFilter.NONCE_HEADER, UUID.randomUUID().toString());
        request.addHeader(InternalHmacFilter.SIG_HEADER, "bad-signature");
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(registrations.get()).isZero();
    }

    @Test
    void prodAcceptsStrongSecret() {
        org.assertj.core.api.Assertions.assertThatCode(
                        () -> new InternalHmacFilter("prod-secret-0123456789abcdef0123456789abcdef",
                                env("prod")))
                .doesNotThrowAnyException();
    }
}
