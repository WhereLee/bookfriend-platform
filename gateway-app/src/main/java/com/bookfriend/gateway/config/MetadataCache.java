package com.bookfriend.gateway.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Short-lived cache for expirable metadata (pricing rules, channel catalog). Never used for
 * balances, holds or ledger data. A TTL of zero disables caching (used by deterministic tests).
 */
@Component
public class MetadataCache {

    /** Sentinel stored for "loader returned null" so misses are negatively cached too (OPS-7). */
    private static final Object NEGATIVE = new Object();

    private final Cache<String, Object> cache;

    public MetadataCache(GatewayProperties properties) {
        long ttlSeconds = properties.getCache().getMetadataTtlSeconds();
        this.cache = ttlSeconds <= 0
                ? null
                : Caffeine.newBuilder()
                        .maximumSize(1000)
                        .expireAfterWrite(Duration.ofSeconds(ttlSeconds))
                        .build();
    }

    @SuppressWarnings("unchecked")
    public <T> T getOrLoad(String key, Supplier<T> loader) {
        if (cache == null) {
            return loader.get();
        }
        Object cached = cache.getIfPresent(key);
        if (cached != null) {
            return cached == NEGATIVE ? null : (T) cached;
        }
        T loaded = loader.get();
        cache.put(key, loaded == null ? NEGATIVE : loaded);
        return loaded;
    }

    public void invalidate(String key) {
        if (cache != null) {
            cache.invalidate(key);
        }
    }
}
