package com.bookfriend.foundation.gateway;

import com.bookfriend.foundation.common.resilience.RedisResilience;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class WsTicketService {

    private static final Logger log = LoggerFactory.getLogger(WsTicketService.class);
    private static final String KEY_PREFIX = "bf:gw:ws-ticket:";

    private final SecureRandom random = new SecureRandom();
    private final StringRedisTemplate redis;
    private final RedisResilience resilience;
    private final Duration ttl;

    @Autowired
    public WsTicketService(StringRedisTemplate redis, RedisResilience resilience,
                           @Value("${bookfriend.gateway.ws-ticket-ttl-seconds:60}") long ttlSeconds) {
        this.redis = redis;
        this.resilience = resilience;
        this.ttl = Duration.ofSeconds(Math.max(1L, ttlSeconds));
    }

    public WsTicketService(StringRedisTemplate redis,
                           @Value("${bookfriend.gateway.ws-ticket-ttl-seconds:60}") long ttlSeconds) {
        this(redis, null, ttlSeconds);
    }

    public long ttlSeconds() {
        return ttl.toSeconds();
    }

    public String issue(long userId, String sessionId) {
        byte[] raw = new byte[24];
        random.nextBytes(raw);
        String value = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        long expiresAt = Instant.now().plus(ttl).toEpochMilli();
        try {
            run(() -> redis.opsForValue().set(key(value),
                    userId + "|" + expiresAt + "|" + sessionId, ttl));
        } catch (RuntimeException error) {
            throw new IllegalStateException("WS ticket store unavailable", error);
        }
        return value;
    }

    public Ticket consume(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String stored;
        try {
            stored = call(() -> redis.opsForValue().getAndDelete(key(value)));
        } catch (RuntimeException error) {
            log.warn("WS ticket consume degraded error={}", error.getClass().getSimpleName());
            return null;
        }
        if (stored == null) {
            return null;
        }
        String[] parts = stored.split("\\|", 3);
        if (parts.length != 3) {
            return null;
        }
        try {
            long userId = Long.parseLong(parts[0]);
            long expiresAt = Long.parseLong(parts[1]);
            if (Instant.now().toEpochMilli() >= expiresAt) {
                return null;
            }
            return new Ticket(userId, parts[2], Instant.ofEpochMilli(expiresAt));
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static String key(String value) {
        return KEY_PREFIX + value;
    }

    private <T> T call(Supplier<T> action) {
        return resilience == null ? action.get() : resilience.execute("ws_ticket", action);
    }

    private void run(Runnable action) {
        if (resilience == null) {
            action.run();
        } else {
            resilience.run("ws_ticket", action);
        }
    }

    public record Ticket(long userId, String sessionId, Instant expiresAt) {
    }
}
