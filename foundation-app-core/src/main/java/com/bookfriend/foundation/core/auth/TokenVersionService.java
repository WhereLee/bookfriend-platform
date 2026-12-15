package com.bookfriend.foundation.core.auth;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.persistence.UserMapper;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class TokenVersionService {

    private static final Logger log = LoggerFactory.getLogger(TokenVersionService.class);
    public static final String KEY_PREFIX = "bf:auth:version:";
    private static final Duration CACHE_TTL = Duration.ofSeconds(300);

    private final UserMapper users;
    private final StringRedisTemplate redis;

    public TokenVersionService(UserMapper users, StringRedisTemplate redis) {
        this.users = users;
        this.redis = redis;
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
        try {
            if (snapshot.exists()) {
                redis.opsForValue().set(KEY_PREFIX + userId,
                        snapshot.version() + "|" + snapshot.status(), CACHE_TTL);
            } else {
                redis.delete(KEY_PREFIX + userId);
            }
        } catch (RuntimeException error) {
            log.warn("token version cache degraded userId={} error={}", userId,
                    error.getClass().getSimpleName());
        }
        return snapshot;
    }

    public void evict(long userId) {
        try {
            redis.delete(KEY_PREFIX + userId);
        } catch (RuntimeException error) {
            log.warn("token version cache evict degraded userId={} error={}", userId,
                    error.getClass().getSimpleName());
        }
    }

    public record TokenSnapshot(boolean exists, int version, String status) {
    }
}
