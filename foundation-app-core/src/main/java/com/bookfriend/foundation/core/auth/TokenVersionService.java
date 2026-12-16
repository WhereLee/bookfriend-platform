package com.bookfriend.foundation.core.auth;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.persistence.UserMapper;
import com.bookfriend.foundation.common.resilience.RedisResilience;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service
public class TokenVersionService {

    private static final Logger log = LoggerFactory.getLogger(TokenVersionService.class);
    public static final String KEY_PREFIX = "bf:auth:version:";
    private static final long CACHE_TTL_MILLIS = 300_000L;

    private static final DefaultRedisScript<Long> CACHE_SCRIPT = new DefaultRedisScript<>(
            """
            local current = redis.call('GET', KEYS[1])
            if current then
              local existing = tonumber(string.match(current, '^(%d+)'))
              local incoming = tonumber(ARGV[1])
              if existing and incoming < existing then
                return 0
              end
            end
            redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
            return 1
            """, Long.class);

    private final UserMapper users;
    private final StringRedisTemplate redis;
    private final RedisResilience resilience;

    @Autowired
    public TokenVersionService(UserMapper users, StringRedisTemplate redis,
                               RedisResilience resilience) {
        this.users = users;
        this.redis = redis;
        this.resilience = resilience;
    }

    public TokenSnapshot current(long userId) {
        User user = users.findById(userId);
        if (user == null) {
            return new TokenSnapshot(false, 0, "MISSING");
        }
        return new TokenSnapshot(true, user.tokenVersion(), user.status().name());
    }

    public TokenSnapshot loadAndCache(long userId) {
        TokenSnapshot snapshot = current(userId);
        cacheSnapshot(userId, snapshot);
        return snapshot;
    }

    public void cacheSnapshot(long userId, TokenSnapshot snapshot) {
        try {
            if (!snapshot.exists()) {
                call(() -> redis.delete(KEY_PREFIX + userId));
                return;
            }
            run(() -> redis.execute(CACHE_SCRIPT, List.of(KEY_PREFIX + userId),
                    Integer.toString(snapshot.version()),
                    snapshot.version() + "|" + snapshot.status(),
                    Long.toString(CACHE_TTL_MILLIS)));
        } catch (RuntimeException error) {
            log.warn("token version cache degraded userId={} error={}", userId,
                    error.getClass().getSimpleName());
        }
    }

    public void evict(long userId) {
        try {
            call(() -> redis.delete(KEY_PREFIX + userId));
        } catch (RuntimeException error) {
            log.warn("token version cache evict degraded userId={} error={}", userId,
                    error.getClass().getSimpleName());
        }
    }

    public void invalidate(long userId) {
        TokenSnapshot fresh = current(userId);
        evict(userId);
        cacheSnapshot(userId, fresh);
    }

    public record TokenSnapshot(boolean exists, int version, String status) {
    }

    private <T> T call(Supplier<T> action) {
        return resilience == null ? action.get() : resilience.execute("token_version_cache", action);
    }

    private void run(Runnable action) {
        if (resilience == null) {
            action.run();
        } else {
            resilience.run("token_version_cache", action);
        }
    }
}
