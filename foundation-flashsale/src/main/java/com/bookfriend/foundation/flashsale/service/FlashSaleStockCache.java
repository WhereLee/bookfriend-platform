package com.bookfriend.foundation.flashsale.service;

import com.bookfriend.foundation.common.resilience.RedisResilience;
import com.bookfriend.foundation.flashsale.domain.Activity;
import com.bookfriend.foundation.flashsale.domain.UserQuota;
import com.bookfriend.foundation.flashsale.persistence.UserQuotaMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class FlashSaleStockCache {

    private static final Logger log = LoggerFactory.getLogger(FlashSaleStockCache.class);

    private static final DefaultRedisScript<List> RESERVE_SCRIPT = new DefaultRedisScript<>(
            """
            local stock = redis.call('GET', KEYS[1])
            if not stock then
              stock = ARGV[1]
              redis.call('SET', KEYS[1], stock, 'PX', ARGV[4])
            end
            local usedRaw = redis.call('GET', KEYS[2])
            local used = usedRaw and tonumber(usedRaw) or tonumber(ARGV[2])
            if tonumber(stock) <= 0 then return {'SOLD_OUT'} end
            if used >= tonumber(ARGV[3]) then return {'LIMIT'} end
            redis.call('DECR', KEYS[1])
            if usedRaw then
              redis.call('INCR', KEYS[2])
            else
              redis.call('SET', KEYS[2], used + 1)
            end
            redis.call('PEXPIRE', KEYS[2], ARGV[4])
            return {'OK'}
            """, List.class);

    private static final DefaultRedisScript<List> RELEASE_SCRIPT = new DefaultRedisScript<>(
            """
            local stock = tonumber(redis.call('GET', KEYS[1]))
            if stock then redis.call('INCR', KEYS[1]) end
            local used = tonumber(redis.call('GET', KEYS[2]))
            if used and used > 0 then redis.call('DECR', KEYS[2]) end
            return {'OK'}
            """, List.class);

    private final StringRedisTemplate redis;
    private final UserQuotaMapper userQuotas;
    private final MeterRegistry metrics;
    private final RedisResilience resilience;

    @Autowired
    public FlashSaleStockCache(StringRedisTemplate redis, UserQuotaMapper userQuotas,
                               MeterRegistry metrics, RedisResilience resilience) {
        this.redis = redis;
        this.userQuotas = userQuotas;
        this.metrics = metrics;
        this.resilience = resilience;
    }

    public FlashSaleStockCache(StringRedisTemplate redis, UserQuotaMapper userQuotas,
                               MeterRegistry metrics) {
        this(redis, userQuotas, metrics, null);
    }

    public Reservation reserve(Activity activity, long userId, LocalDateTime now) {
        try {
            int initialStock = Math.max(0, activity.quota() - activity.sold());
            Integer used = userQuotas.findUsed(activity.id(), userId);
            int initialUsed = used == null ? 0 : used;
            List<?> result = call("reserve", () -> redis.execute(RESERVE_SCRIPT,
                    List.of(stockKey(activity.id()), userKey(activity.id(), userId)),
                    Integer.toString(initialStock), Integer.toString(initialUsed),
                    Integer.toString(activity.perUserLimit()),
                    Long.toString(ttlMillis(activity, now))));
            String decision = result == null || result.isEmpty() ? "DEGRADED"
                    : String.valueOf(result.get(0));
            if ("SOLD_OUT".equals(decision)) {
                metrics.counter("flashsale_redis_decisions_total", "result", "sold_out").increment();
                return new Reservation(Decision.SOLD_OUT, false);
            }
            if ("LIMIT".equals(decision)) {
                metrics.counter("flashsale_redis_decisions_total", "result", "limit").increment();
                return new Reservation(Decision.LIMIT_REACHED, false);
            }
            if ("OK".equals(decision)) {
                metrics.counter("flashsale_redis_decisions_total", "result", "reserved").increment();
                return new Reservation(Decision.OK, true);
            }
            degraded("unexpected");
            return new Reservation(Decision.DEGRADED, false);
        } catch (RuntimeException error) {
            degraded(error.getClass().getSimpleName());
            return new Reservation(Decision.DEGRADED, false);
        }
    }

    public void warmUp(Activity activity, LocalDateTime now) {
        try {
            run("warmup", () -> writeStock(activity, now));
            metrics.counter("flashsale_stock_warmup_total").increment();
        } catch (RuntimeException error) {
            degraded("warmup:" + error.getClass().getSimpleName());
        }
    }

    public void rebuild(Activity activity, LocalDateTime now) {
        try {
            run("rebuild", () -> {
                writeStock(activity, now);
                reconcileUserQuotas(activity, ttlMillis(activity, now));
            });
            metrics.counter("flashsale_stock_rebuild_total").increment();
        } catch (RuntimeException error) {
            degraded("rebuild:" + error.getClass().getSimpleName());
        }
    }

    public Integer readStock(long activityId) {
        try {
            return call("readStock", () -> readStockRaw(activityId));
        } catch (RuntimeException error) {
            degraded("read:" + error.getClass().getSimpleName());
            return null;
        }
    }

    public ReconcileResult reconcile(Activity activity, LocalDateTime now) {
        int dbRemaining = Math.max(0, activity.quota() - activity.sold());
        try {
            Integer redisStock = call("reconcile.stock", () -> readStockRaw(activity.id()));
            boolean stockRepaired = false;
            if (redisStock == null || redisStock != dbRemaining) {
                run("reconcile.writeStock", () -> writeStock(activity, now));
                stockRepaired = true;
            }
            boolean usersRepaired = call("reconcile.users",
                    () -> reconcileUserQuotas(activity, ttlMillis(activity, now)));
            boolean repaired = stockRepaired || usersRepaired;
            metrics.counter("flashsale_stock_reconcile_total", "result",
                    repaired ? "repaired" : "ok").increment();
            return new ReconcileResult(repaired, redisStock, dbRemaining, false);
        } catch (RuntimeException error) {
            degraded("reconcile:" + error.getClass().getSimpleName());
            metrics.counter("flashsale_stock_reconcile_total", "result", "degraded").increment();
            return new ReconcileResult(false, null, dbRemaining, true);
        }
    }

    public void release(long activityId, long userId) {
        try {
            run("release", () -> redis.execute(RELEASE_SCRIPT,
                    List.of(stockKey(activityId), userKey(activityId, userId))));
        } catch (RuntimeException error) {
            degraded(error.getClass().getSimpleName());
        }
    }

    public void invalidate(long activityId, long userId) {
        try {
            run("invalidate", () -> redis.delete(
                    List.of(stockKey(activityId), userKey(activityId, userId))));
        } catch (RuntimeException error) {
            degraded(error.getClass().getSimpleName());
        }
    }

    public void evictActivity(long activityId) {
        try {
            run("evictActivity", () -> deleteByPattern("bf:fs:{" + activityId + "}:*"));
        } catch (RuntimeException error) {
            degraded(error.getClass().getSimpleName());
        }
    }

    private boolean reconcileUserQuotas(Activity activity, long ttlMillis) {
        Map<Long, Integer> dbUsed = new HashMap<>();
        for (UserQuota quota : userQuotas.listActiveByActivity(activity.id())) {
            if (quota.used() > 0) {
                dbUsed.put(quota.userId(), quota.used());
            }
        }
        String pattern = "bf:fs:{" + activity.id() + "}:user:*";
        Set<Long> kept = new HashSet<>();
        List<String> stale = new ArrayList<>();
        try (Cursor<String> cursor = redis.scan(
                ScanOptions.scanOptions().match(pattern).count(200).build())) {
            while (cursor.hasNext()) {
                String key = cursor.next();
                Long userId = parseUserId(key);
                Integer dbValue = userId == null ? null : dbUsed.get(userId);
                Integer redisValue = parseInteger(redis.opsForValue().get(key));
                if (userId != null && dbValue != null && dbValue.equals(redisValue)) {
                    kept.add(userId);
                } else {
                    stale.add(key);
                }
            }
        }
        boolean changed = false;
        if (!stale.isEmpty()) {
            redis.delete(stale);
            changed = true;
        }
        for (Map.Entry<Long, Integer> entry : dbUsed.entrySet()) {
            if (kept.contains(entry.getKey())) {
                continue;
            }
            redis.opsForValue().set(userKey(activity.id(), entry.getKey()),
                    Integer.toString(entry.getValue()), Duration.ofMillis(ttlMillis));
            changed = true;
        }
        metrics.counter("flashsale_user_quota_reconcile_total", "result",
                changed ? "repaired" : "ok").increment();
        return changed;
    }

    private Integer readStockRaw(long activityId) {
        String raw = redis.opsForValue().get(stockKey(activityId));
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return Math.max(0, Integer.parseInt(raw.trim()));
    }

    private void deleteByPattern(String pattern) {
        List<String> batch = new ArrayList<>();
        try (Cursor<String> cursor = redis.scan(
                ScanOptions.scanOptions().match(pattern).count(200).build())) {
            while (cursor.hasNext()) {
                batch.add(cursor.next());
                if (batch.size() >= 200) {
                    redis.delete(batch);
                    batch.clear();
                }
            }
        }
        if (!batch.isEmpty()) {
            redis.delete(batch);
        }
    }

    private void writeStock(Activity activity, LocalDateTime now) {
        int remaining = Math.max(0, activity.quota() - activity.sold());
        redis.opsForValue().set(stockKey(activity.id()), Integer.toString(remaining),
                Duration.ofMillis(ttlMillis(activity, now)));
    }

    private static Long parseUserId(String key) {
        int index = key.lastIndexOf(':');
        if (index < 0 || index == key.length() - 1) {
            return null;
        }
        try {
            return Long.parseLong(key.substring(index + 1));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static Integer parseInteger(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static long ttlMillis(Activity activity, LocalDateTime now) {
        return Math.max(1000L, Duration.between(now, activity.endsAt()).toMillis() + 60_000L);
    }

    private static String stockKey(long activityId) {
        return "bf:fs:{" + activityId + "}:stock";
    }

    private static String userKey(long activityId, long userId) {
        return "bf:fs:{" + activityId + "}:user:" + userId;
    }

    private <T> T call(String operation, Supplier<T> action) {
        return resilience == null ? action.get() : resilience.execute("flashsale", action);
    }

    private void run(String operation, Runnable action) {
        if (resilience == null) {
            action.run();
        } else {
            resilience.run("flashsale", action);
        }
    }

    private void degraded(String reason) {
        metrics.counter("flashsale_redis_degraded_total", "reason", reason).increment();
        log.warn("flashsale stock cache degraded reason={}", reason);
    }

    public enum Decision { OK, SOLD_OUT, LIMIT_REACHED, DEGRADED }

    public record Reservation(Decision decision, boolean redisReserved) {
    }

    public record ReconcileResult(boolean repaired, Integer redisBefore, int dbRemaining,
                                  boolean redisUnavailable) {
    }
}
