package com.bookfriend.foundation.quota.service;

import com.bookfriend.foundation.common.resilience.RedisResilience;
import com.bookfriend.foundation.quota.domain.PricingRule;
import com.bookfriend.foundation.quota.persistence.PricingMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class PricingCache {

    private static final Logger log = LoggerFactory.getLogger(PricingCache.class);

    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;
    private final RedisResilience resilience;
    private final long ttlSeconds;

    @Autowired
    public PricingCache(StringRedisTemplate redis, MeterRegistry metrics, RedisResilience resilience,
                        @Value("${bookfriend.cache.pricing-ttl-seconds:120}") long ttlSeconds) {
        this.redis = redis;
        this.metrics = metrics;
        this.resilience = resilience;
        this.ttlSeconds = Math.max(1L, ttlSeconds);
    }

    public PricingCache(StringRedisTemplate redis, MeterRegistry metrics, long ttlSeconds) {
        this(redis, metrics, null, ttlSeconds);
    }

    public PricingRule findDefault(PricingMapper mapper, LocalDateTime now) {
        return getOrLoad("pricing:default", PricingRule.class, () -> mapper.findDefault(now));
    }

    public PricingRule findForModel(PricingMapper mapper, String provider, String model,
                                    LocalDateTime now) {
        String key = "pricing:model:" + provider.trim().toLowerCase(java.util.Locale.ROOT)
                + ":" + model.trim().toLowerCase(java.util.Locale.ROOT);
        return getOrLoad(key, PricingRule.class, () -> mapper.findForModel(provider, model, now));
    }

    public void evict(String provider, String model) {
        try {
            call("evict", () -> {
                redis.delete("bf:cache:pricing:default");
                if (provider != null && model != null) {
                    redis.delete("bf:cache:pricing:model:"
                            + provider.trim().toLowerCase(java.util.Locale.ROOT)
                            + ":" + model.trim().toLowerCase(java.util.Locale.ROOT));
                }
                return null;
            });
        } catch (RuntimeException error) {
            degraded("evict", error);
        }
    }

    private PricingRule getOrLoad(String suffix, Class<PricingRule> type,
                                  java.util.function.Supplier<PricingRule> loader) {
        String key = "bf:cache:" + suffix;
        try {
            String raw = call("get", () -> redis.opsForValue().get(key));
            if (raw != null && !raw.isBlank()) {
                PricingRule rule = decode(raw);
                if (rule != null) {
                    metric("hit", suffix);
                    return rule;
                }
            }
        } catch (RuntimeException error) {
            degraded("get", error);
        }
        metric("miss", suffix);
        PricingRule rule = loader.get();
        if (rule != null) {
            try {
                call("set", () -> {
                    redis.opsForValue().set(key, encode(rule), Duration.ofSeconds(ttlSeconds));
                    return null;
                });
            } catch (RuntimeException error) {
                degraded("set", error);
            }
        }
        return rule;
    }

    private static String encode(PricingRule rule) {
        return String.join("|", Long.toString(rule.id()), rule.provider(), rule.model(),
                Long.toString(rule.inputCreditsPerK()), Long.toString(rule.outputCreditsPerK()),
                Long.toString(rule.reasoningCreditsPerK()), Long.toString(rule.cachedCreditsPerK()));
    }

    private static PricingRule decode(String raw) {
        String[] parts = raw.split("\\|", -1);
        if (parts.length != 7) {
            return null;
        }
        try {
            return new PricingRule(Long.parseLong(parts[0]), parts[1], parts[2],
                    Long.parseLong(parts[3]), Long.parseLong(parts[4]),
                    Long.parseLong(parts[5]), Long.parseLong(parts[6]));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private void metric(String result, String key) {
        metrics.counter("cache_operations_total", "cache", "pricing", "result", result).increment();
    }

    private <T> T call(String operation, Supplier<T> action) {
        return resilience == null ? action.get()
                : resilience.execute("pricing", action);
    }

    private void degraded(String operation, RuntimeException error) {
        metrics.counter("cache_operations_total", "cache", "pricing", "result", "degraded").increment();
        log.warn("pricing cache degraded operation={} error={}", operation,
                error.getClass().getSimpleName());
    }
}
