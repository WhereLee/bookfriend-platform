package com.bookfriend.foundation.flashsale.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.flashsale.domain.Activity;
import com.bookfriend.foundation.flashsale.persistence.UserQuotaMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class FlashSaleStockCacheTest {

    @Test
    void redisFailureDegradesToDatabaseDecision() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenThrow(new IllegalStateException("redis down"));
        when(redis.execute(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString()))
                .thenThrow(new IllegalStateException("redis down"));
        UserQuotaMapper quotas = mock(UserQuotaMapper.class);
        FlashSaleStockCache cache = new FlashSaleStockCache(redis, quotas,
                new SimpleMeterRegistry());
        LocalDateTime now = LocalDateTime.of(2026, 1, 1, 12, 0);
        Activity activity = new Activity(1L, 2L, "活动", 1000, 5, 1, 1, 5,
                now.minusMinutes(1), now.plusHours(1), "ACTIVE", 0);

        FlashSaleStockCache.Reservation reservation = cache.reserve(activity, 7L, now);
        assertEquals(FlashSaleStockCache.Decision.DEGRADED, reservation.decision());
        assertFalse(reservation.redisReserved());
        assertNull(cache.readStock(1L));

        FlashSaleStockCache.ReconcileResult result = cache.reconcile(activity, now);
        assertTrue(result.redisUnavailable());
        assertFalse(result.repaired());
        assertEquals(4, result.dbRemaining());
    }
}
