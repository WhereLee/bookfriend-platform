package com.bookfriend.foundation.flashsale.service;

import com.bookfriend.foundation.flashsale.domain.Activity;
import com.bookfriend.foundation.flashsale.persistence.UserQuotaMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
            local used = tonumber(redis.call('GET', KEYS[2]) or ARGV[2])
            if tonumber(stock) <= 0 then return {'SOLD_OUT'} end
            if used >= tonumber(ARGV[3]) then return {'LIMIT'} end
            redis.call('DECR', KEYS[1])
            redis.call('INCR', KEYS[2])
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

    public FlashSaleStockCache(StringRedisTemplate redis, UserQuotaMapper userQuotas,
                               MeterRegistry metrics) {
        this.redis = redis;
        this.userQuotas = userQuotas;
        this.metrics = metrics;
    }

    public Reservation reserve(Activity activity, long userId, LocalDateTime now) {
        try {
            int initialStock = Math.max(0, activity.quota() - activity.sold());
            Integer used = userQuotas.findUsed(activity.id(), userId);
            int initialUsed = used == null ? 0 : used;
            long ttlMillis = Math.max(1000L,
                    Duration.between(now, activity.endsAt()).toMillis() + 60_000L);
            List<?> result = redis.execute(RESERVE_SCRIPT,
                    List.of(stockKey(activity.id()), userKey(activity.id(), userId)),
                    Integer.toString(initialStock), Integer.toString(initialUsed),
                    Integer.toString(activity.perUserLimit()), Long.toString(ttlMillis));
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

    public void release(long activityId, long userId) {
        try {
            redis.execute(RELEASE_SCRIPT, List.of(stockKey(activityId), userKey(activityId, userId)));
        } catch (RuntimeException error) {
            degraded(error.getClass().getSimpleName());
        }
    }

    public void invalidate(long activityId, long userId) {
        try {
            redis.delete(List.of(stockKey(activityId), userKey(activityId, userId)));
        } catch (RuntimeException error) {
            degraded(error.getClass().getSimpleName());
        }
    }

    public void evictActivity(long activityId) {
        try {
            redis.delete(List.of(stockKey(activityId), "bf:fs:{" + activityId + "}:users"));
        } catch (RuntimeException error) {
            degraded(error.getClass().getSimpleName());
        }
    }

    private static String stockKey(long activityId) {
        return "bf:fs:{" + activityId + "}:stock";
    }

    private static String userKey(long activityId, long userId) {
        return "bf:fs:{" + activityId + "}:user:" + userId;
    }

    private void degraded(String reason) {
        metrics.counter("flashsale_redis_degraded_total", "reason", reason).increment();
        log.warn("flashsale stock cache degraded reason={}", reason);
    }

    public enum Decision { OK, SOLD_OUT, LIMIT_REACHED, DEGRADED }

    public record Reservation(Decision decision, boolean redisReserved) {
    }
}
