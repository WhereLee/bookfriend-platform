package com.bookfriend.foundation.core.catalog;

import com.bookfriend.foundation.catalog.domain.Book;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.common.resilience.RedisResilience;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class CatalogCache {

    private static final Logger log = LoggerFactory.getLogger(CatalogCache.class);

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final MeterRegistry metrics;
    private final RedisResilience resilience;
    private final long ttlSeconds;

    @Autowired
    public CatalogCache(StringRedisTemplate redis, JsonMapper json, MeterRegistry metrics,
                        RedisResilience resilience,
                        @Value("${bookfriend.cache.catalog-ttl-seconds:120}") long ttlSeconds) {
        this.redis = redis;
        this.json = json;
        this.metrics = metrics;
        this.resilience = resilience;
        this.ttlSeconds = Math.max(1L, ttlSeconds);
    }

    public CatalogCache(StringRedisTemplate redis, JsonMapper json, MeterRegistry metrics,
                        long ttlSeconds) {
        this(redis, json, metrics, null, ttlSeconds);
    }

    public List<Book> booksByOwner(long userId, Supplier<List<Book>> loader) {
        String key = "bf:cache:books:owner:" + userId;
        try {
            String raw = call(() -> redis.opsForValue().get(key));
            if (raw != null && !raw.isBlank()) {
                Book[] cached = json.readValue(raw, Book[].class);
                metric("books-owner", "hit");
                return List.of(cached);
            }
        } catch (RuntimeException error) {
            degraded("books-owner", error);
        }
        metric("books-owner", "miss");
        List<Book> value = loader.get();
        put(key, value.toArray());
        return value;
    }

    public Book book(long bookId, Supplier<Book> loader) {
        String key = "bf:cache:book:" + bookId;
        try {
            String raw = call(() -> redis.opsForValue().get(key));
            if (raw != null && !raw.isBlank()) {
                metric("book", "hit");
                return json.readValue(raw, Book.class);
            }
        } catch (RuntimeException error) {
            degraded("book", error);
        }
        metric("book", "miss");
        Book value = loader.get();
        put(key, value);
        return value;
    }

    public List<Product> activeProducts(Supplier<List<Product>> loader) {
        String key = "bf:cache:products:active";
        try {
            String raw = call(() -> redis.opsForValue().get(key));
            if (raw != null && !raw.isBlank()) {
                Product[] cached = json.readValue(raw, Product[].class);
                metric("products-active", "hit");
                return List.of(cached);
            }
        } catch (RuntimeException error) {
            degraded("products-active", error);
        }
        metric("products-active", "miss");
        List<Product> value = loader.get();
        put(key, value.toArray());
        return value;
    }

    public void evictOwnerBooks(long userId) {
        evict("bf:cache:books:owner:" + userId);
    }

    public void evictBook(long bookId) {
        evict("bf:cache:book:" + bookId);
    }

    public void evictActiveProducts() {
        evict("bf:cache:products:active");
    }

    private void put(String key, Object value) {
        try {
            call(() -> {
                redis.opsForValue().set(key, json.writeValueAsString(value),
                        java.time.Duration.ofSeconds(ttlSeconds));
                return null;
            });
        } catch (RuntimeException error) {
            degraded(key.substring(key.lastIndexOf(':') + 1), error);
        }
    }

    private void evict(String key) {
        try {
            call(() -> redis.delete(key));
        } catch (RuntimeException error) {
            degraded("evict", error);
        }
    }

    private <T> T call(java.util.function.Supplier<T> action) {
        return resilience == null ? action.get() : resilience.execute("catalog", action);
    }

    private void metric(String cache, String result) {
        metrics.counter("cache_operations_total", "cache", cache, "result", result).increment();
    }

    private void degraded(String cache, RuntimeException error) {
        metrics.counter("cache_operations_total", "cache", cache, "result", "degraded").increment();
        log.warn("catalog cache degraded cache={} error={}", cache, error.getClass().getSimpleName());
    }
}
