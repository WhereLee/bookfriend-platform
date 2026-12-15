package com.bookfriend.foundation.quota.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.quota.domain.PricingRule;
import com.bookfriend.foundation.quota.persistence.PricingMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class PricingCacheTest {

    @Test
    @SuppressWarnings("unchecked")
    void cachesDefaultRuleAndDecodesIt() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        PricingMapper mapper = mock(PricingMapper.class);
        when(redis.opsForValue()).thenReturn(ops);
        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 0, 0);
        PricingRule rule = new PricingRule(1, "default", "default", 1, 2, 2, 0);
        when(mapper.findDefault(now)).thenReturn(rule);
        when(ops.get("bf:cache:pricing:default")).thenReturn(null);
        PricingCache cache = new PricingCache(redis, new SimpleMeterRegistry(), 60);

        assertEquals(rule, cache.findDefault(mapper, now));
        verify(ops).set(eq("bf:cache:pricing:default"), eq("1|default|default|1|2|2|0"), any(Duration.class));

        when(ops.get("bf:cache:pricing:default")).thenReturn("1|default|default|1|2|2|0");
        assertEquals(rule, cache.findDefault(mapper, now));
        verify(mapper, times(1)).findDefault(now);
    }

    @Test
    @SuppressWarnings("unchecked")
    void evictDeletesCorrectPrefixedKeys() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        PricingCache cache = new PricingCache(redis, new SimpleMeterRegistry(), 60);
        cache.evict("MiMo", "T");
        verify(redis).delete("bf:cache:pricing:default");
        verify(redis).delete("bf:cache:pricing:model:mimo:t");
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisFailureFallsBackToDatabase() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        PricingMapper mapper = mock(PricingMapper.class);
        when(redis.opsForValue()).thenReturn(ops);
        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 0, 0);
        PricingRule rule = new PricingRule(2, "mimo", "t", 1, 2, 2, 0);
        when(ops.get(any())).thenThrow(new RuntimeException("redis down"));
        when(mapper.findForModel("MiMo", "T", now)).thenReturn(rule);
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        PricingCache cache = new PricingCache(redis, metrics, 60);

        assertEquals(rule, cache.findForModel(mapper, "MiMo", "T", now));
        assertEquals(1.0, metrics.counter("cache_operations_total", "cache", "pricing",
                "result", "degraded").count());
    }
}
