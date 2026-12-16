package com.bookfriend.foundation.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.bookfriend.foundation.common.resilience.RedisResilience;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

class GatewayRateLimitFilterTest {

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectsWhenQuotaExceeded() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        doReturn(List.of(0L, 5000L)).when(redis).execute(any(), anyList(), any(), any());
        GatewayRateLimitFilter filter = new GatewayRateLimitFilter(redis, new SimpleMeterRegistry(), 10, 5, 60);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/models");
        request.setRemoteAddr("203.0.113.9");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean called = new AtomicBoolean();
        FilterChain chain = (req, res) -> called.set(true);

        filter.doFilter(request, response, chain);

        assertEquals(429, response.getStatus());
        assertEquals("5", response.getHeader("Retry-After"));
        assertNotNull(response.getHeader("X-Request-Id"));
        assertTrue(response.getContentAsString().contains("RATE_LIMITED"));
        assertTrue(!called.get());
    }

    @Test
    void allowsWhenUnderQuota() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        doReturn(List.of(1L, 50000L)).when(redis).execute(any(), anyList(), any(), any());
        GatewayRateLimitFilter filter = new GatewayRateLimitFilter(redis, new SimpleMeterRegistry(), 10, 5, 60);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/models");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean called = new AtomicBoolean();
        filter.doFilter(request, response, (req, res) -> called.set(true));
        assertTrue(called.get());
    }

    @Test
    void redisFailureFailsOpen() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        doThrow(new RuntimeException("redis down")).when(redis).execute(any(), anyList(), any(), any());
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        GatewayRateLimitFilter filter = new GatewayRateLimitFilter(redis, metrics, 10, 5, 60);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/models");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean called = new AtomicBoolean();
        filter.doFilter(request, response, (req, res) -> called.set(true));
        assertTrue(called.get());
        assertEquals(1.0, metrics.counter("gateway_rate_limit_degraded_total", "scope", "ip").count());
    }

    @Test
    void healthPathIsExempt() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        GatewayRateLimitFilter filter = new GatewayRateLimitFilter(redis, new SimpleMeterRegistry(), 10, 5, 60);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/actuator/health/readiness");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean called = new AtomicBoolean();
        filter.doFilter(request, response, (req, res) -> called.set(true));
        assertTrue(called.get());
        verify(redis, never()).execute(any(), anyList(), any(), any());
    }

    @Test
    void redisFailureOpensCircuitAndShortCircuitsFurtherCalls() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        doThrow(new RuntimeException("redis down")).when(redis).execute(any(), anyList(), any(), any());
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        RedisResilience resilience = new RedisResilience(metrics, Clock.systemUTC(), 50, 2, 2,
                500, 4);
        GatewayRateLimitFilter filter = new GatewayRateLimitFilter(redis, metrics, resilience,
                10, 5, 60);
        for (int index = 0; index < 3; index++) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/models");
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicBoolean called = new AtomicBoolean();
            filter.doFilter(request, response, (req, res) -> called.set(true));
            assertTrue(called.get());
        }
        verify(redis, times(2)).execute(any(), anyList(), any(), any());
        assertEquals(1.0, metrics.counter("redis_resilience_rejected_total", "component",
                "rate_limit", "reason", "circuit_open").count());
    }
}
