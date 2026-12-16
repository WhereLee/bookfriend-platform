package com.bookfriend.foundation.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.common.resilience.CircuitBreaker;
import com.bookfriend.foundation.common.resilience.RedisResilience;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

class GatewayTokenVersionFilterTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisFailureFallsBackToCoreAndOpensCircuitWithoutBlockingRequests() throws Exception {
        CoreInternalClient core = mock(CoreInternalClient.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenThrow(new IllegalStateException("redis down"));
        when(core.tokenVersion(42L)).thenReturn(
                new CoreInternalClient.TokenVersion(true, 3, "ACTIVE"));
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        RedisResilience resilience = new RedisResilience(metrics, Clock.systemUTC(), 50, 2, 2,
                500, 4);
        GatewayTokenVersionFilter filter = new GatewayTokenVersionFilter(core, redis, metrics,
                new MockEnvironment(), resilience);

        for (int index = 0; index < 3; index++) {
            MockFilterChain chain = new MockFilterChain();
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request("42", 3), response, chain);
            assertEquals(200, response.getStatus());
            assertNotNull(chain.getRequest(), "request should pass through on core fallback");
        }
        verify(core, times(3)).tokenVersion(42L);
        verify(ops, times(2)).get(anyString());
        assertEquals(CircuitBreaker.State.OPEN, resilience.state("token_version"));
        assertEquals(3.0, counter(metrics, "gateway_token_version_cache_degraded_total"));
        assertEquals(2.0, counter(metrics, "redis_resilience_degraded_total", "token_version",
                "IllegalStateException"));
        assertEquals(1.0, counter(metrics, "redis_resilience_rejected_total", "token_version",
                "circuit_open"));

        when(core.tokenVersion(anyLong()))
                .thenThrow(new CoreInternalClient.CoreUnavailableException("core down"));
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request("42", 3), response, chain);
        assertEquals(503, response.getStatus());
        assertTrue(response.getContentAsString().contains("token_version_unavailable"));
        assertNull(chain.getRequest());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cachedVersionAllowsValidTokenAndRejectsRevokedTokenWithoutCoreCall() throws Exception {
        CoreInternalClient core = mock(CoreInternalClient.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("bf:auth:version:42")).thenReturn("3|ACTIVE");
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        GatewayTokenVersionFilter filter = new GatewayTokenVersionFilter(core, redis, metrics,
                new MockEnvironment());

        MockFilterChain validChain = new MockFilterChain();
        MockHttpServletResponse validResponse = new MockHttpServletResponse();
        filter.doFilter(request("42", 3), validResponse, validChain);
        assertEquals(200, validResponse.getStatus());
        assertNotNull(validChain.getRequest());
        verify(core, never()).tokenVersion(anyLong());

        when(ops.get("bf:auth:version:42")).thenReturn("2|ACTIVE");
        MockFilterChain revokedChain = new MockFilterChain();
        MockHttpServletResponse revokedResponse = new MockHttpServletResponse();
        filter.doFilter(request("42", 3), revokedResponse, revokedChain);
        assertEquals(401, revokedResponse.getStatus());
        assertTrue(revokedResponse.getContentAsString().contains("token_version_revoked"));
        assertNull(revokedChain.getRequest());
        verify(core, never()).tokenVersion(anyLong());
    }

    private static MockHttpServletRequest request(String subject, int version) {
        Jwt jwt = Jwt.withTokenValue("token").header("alg", "HS256").subject(subject)
                .claim("ver", version).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        return new MockHttpServletRequest("GET", "/commerce/orders");
    }

    private static double counter(SimpleMeterRegistry metrics, String name) {
        return counter(metrics, name, null, null);
    }

    private static double counter(SimpleMeterRegistry metrics, String name, String component,
                                  String reason) {
        return metrics.find(name).counters().stream()
                .filter(item -> component == null || component.equals(item.getId().getTag("component")))
                .filter(item -> reason == null || reason.equals(item.getId().getTag("reason")))
                .mapToDouble(Counter::count).sum();
    }
}
