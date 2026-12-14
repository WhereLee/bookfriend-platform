package com.bookfriend.foundation.core.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.common.HmacSigner;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;






class InternalHmacFilterEncodedPathTest {

    static final String SECRET = "core-encoded-secret-0123456789";
    static final AtomicInteger PING_HITS = new AtomicInteger();

    @RestController
    static class ProbeController {

        @GetMapping("/internal/ping")
        String ping() {
            PING_HITS.incrementAndGet();
            return "pong";
        }

        @GetMapping("/api/catalog/books")
        String books() {
            return "[]";
        }
    }

    @BeforeEach
    void reset() {
        PING_HITS.set(0);
    }

    private static MockEnvironment env(String... profiles) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profiles);
        return environment;
    }

    private static MockMvc mvc(InternalHmacFilter filter) {
        var builder = MockMvcBuilders.standaloneSetup(new ProbeController());
        if (filter != null) {
            builder.addFilters(filter);
        }
        return builder.build();
    }


    private static MockHttpServletRequestBuilder rawGet(String rawUri) {
        return get("/internal/ping").with(request -> {
            request.setRequestURI(rawUri);
            return request;
        });
    }

    private static MockHttpServletRequestBuilder signedGet(String rawUri, String target)
            throws Exception {
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String signature = HmacSigner.sign(SECRET, "GET", target, timestamp, nonce, new byte[0]);
        return rawGet(rawUri)
                .header(InternalHmacFilter.TS_HEADER, timestamp)
                .header(InternalHmacFilter.NONCE_HEADER, nonce)
                .header(InternalHmacFilter.SIG_HEADER, signature);
    }

    @Test
    void encodedInternalPathsAreIntercepted() throws Exception {
        MockMvc guarded = mvc(new InternalHmacFilter(SECRET, env()));
        for (String uri : List.of("/%69nternal/ping", "/inte%72nal/ping")) {
            MockHttpServletResponse response = guarded.perform(rawGet(uri))
                    .andExpect(status().isUnauthorized())
                    .andReturn().getResponse();
            assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                    .as(uri).contains("\"code\":\"UNAUTHORIZED\"");
            assertThat(PING_HITS.get()).as(uri).isZero();
        }
    }

    @Test
    void encodedPathsReallyRouteToControllerWithoutFilter() throws Exception {

        MockMvc unguarded = mvc(null);
        for (String uri : List.of("/%69nternal/ping", "/inte%72nal/ping")) {
            PING_HITS.set(0);
            unguarded.perform(rawGet(uri)).andExpect(status().isOk());
            assertThat(PING_HITS.get()).as(uri).isEqualTo(1);
        }
    }

    @Test
    void literalInternalPathWithoutSignatureIsRejected() throws Exception {
        MockMvc guarded = mvc(new InternalHmacFilter(SECRET, env()));
        guarded.perform(rawGet("/internal/ping")).andExpect(status().isUnauthorized());
        assertThat(PING_HITS.get()).isZero();
    }

    @Test
    void validSignatureStillPassesAndReachesController() throws Exception {
        MockMvc guarded = mvc(new InternalHmacFilter(SECRET, env()));
        guarded.perform(signedGet("/internal/ping", "/internal/ping"))
                .andExpect(status().isOk());
        assertThat(PING_HITS.get()).isEqualTo(1);
    }

    @Test
    void nonInternalPathsAreNotAffected() throws Exception {
        MockMvc guarded = mvc(new InternalHmacFilter(SECRET, env()));
        guarded.perform(get("/api/catalog/books")).andExpect(status().isOk());
    }

    @Test
    void localProfileBlankSecretKeepsDirectPass() throws Exception {
        MockMvc guarded = mvc(new InternalHmacFilter("", env("local")));
        guarded.perform(rawGet("/internal/ping")).andExpect(status().isOk());
        assertThat(PING_HITS.get()).isEqualTo(1);
    }
}
