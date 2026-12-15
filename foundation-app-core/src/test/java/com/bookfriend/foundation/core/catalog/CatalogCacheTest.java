package com.bookfriend.foundation.core.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.catalog.domain.Book;
import com.bookfriend.foundation.catalog.domain.BookStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.json.JsonMapper;

class CatalogCacheTest {

    @Test
    @SuppressWarnings("unchecked")
    void cachesBookListAndReadsItBack() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        JsonMapper json = JsonMapper.builder().build();
        CatalogCache cache = new CatalogCache(redis, json, new SimpleMeterRegistry(), 60);
        Book book = new Book(7, 3, "Title", "upload", 9, BookStatus.REGISTERED, null, "fp",
                LocalDateTime.of(2026, 12, 15, 8, 0));
        when(ops.get("bf:cache:books:owner:3")).thenReturn(null);
        assertEquals(List.of(book), cache.booksByOwner(3, () -> List.of(book)));
        ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
        verify(ops).set(eq("bf:cache:books:owner:3"), stored.capture(), any(Duration.class));
        when(ops.get("bf:cache:books:owner:3")).thenReturn(stored.getValue());
        int[] loads = {0};
        assertEquals(List.of(book), cache.booksByOwner(3, () -> {
            loads[0]++;
            return List.of();
        }));
        assertEquals(0, loads[0]);
    }
}
