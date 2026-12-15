package com.bookfriend.foundation.gateway;

import com.bookfriend.foundation.common.HmacSigner;
import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;


@Component
public class CoreInternalClient {

    public static final String TS_HEADER = "X-Bookfriend-Timestamp";
    public static final String NONCE_HEADER = "X-Bookfriend-Nonce";
    public static final String SIG_HEADER = "X-Bookfriend-Signature";

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final JsonMapper json;
    private final String baseUrl;
    private final String secret;
    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;
    private final long cacheTtlSeconds;

    public CoreInternalClient(JsonMapper json,
                              org.springframework.core.env.Environment environment,
                              String baseUrl,
                              String secret) {
        this(json, environment, baseUrl, secret, null, null, 30);
    }

    @Autowired
    public CoreInternalClient(JsonMapper json,
                              org.springframework.core.env.Environment environment,
                              @Value("${bookfriend.gateway.commerce-base-url:http://commerce-core:8081}") String baseUrl,
                              @Value("${bookfriend.gateway.context-secret:}") String secret,
                              ObjectProvider<StringRedisTemplate> redisProvider,
                              ObjectProvider<MeterRegistry> metricsProvider,
                              @Value("${bookfriend.gateway.ownership-cache-ttl-seconds:30}") long cacheTtlSeconds) {
        this.json = json;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.secret = secret == null ? "" : secret;
        this.redis = redisProvider == null ? null : redisProvider.getIfAvailable();
        this.metrics = metricsProvider == null ? null : metricsProvider.getIfAvailable();
        this.cacheTtlSeconds = Math.max(1L, cacheTtlSeconds);
        if (environment.matchesProfiles("prod") && InternalSecrets.isDevPlaceholder(this.secret)) {
            throw InternalSecrets.prodGuardFailure();
        }
    }

    public SessionOwner sessionOwner(String sessionId) {
        String key = sessionOwnerKey(sessionId);
        SessionOwner cached = cachedSessionOwner(key);
        if (cached != null) {
            metric("gateway_ownership_cache_total", "result", "hit", "type", "session");
            return cached;
        }
        metric("gateway_ownership_cache_total", "result", "miss", "type", "session");
        JsonNode body = call("GET", "/internal/session-owners/" + sessionId, null);
        SessionOwner owner = new SessionOwner(body.path("owned").asBoolean(false),
                body.hasNonNull("user_id") ? body.get("user_id").asLong() : null,
                body.hasNonNull("book_id") ? body.get("book_id").asLong() : null);
        putSessionOwner(key, owner);
        return owner;
    }

    public BookOwner bookOwner(long bookId) {
        String key = bookOwnerKey(bookId);
        BookOwner cached = cachedBookOwner(key);
        if (cached != null) {
            metric("gateway_ownership_cache_total", "result", "hit", "type", "book");
            return cached;
        }
        metric("gateway_ownership_cache_total", "result", "miss", "type", "book");
        JsonNode body = call("GET", "/internal/books/" + bookId, null);
        BookOwner owner = new BookOwner(body.path("exists").asBoolean(false),
                body.hasNonNull("owner_user_id") ? body.get("owner_user_id").asLong() : null);
        if (owner.exists()) {
            put(key, java.util.List.of(Boolean.toString(owner.exists()),
                    owner.ownerUserId() == null ? "" : owner.ownerUserId().toString()));
        }
        return owner;
    }

    public void registerSession(long userId, String sessionId, long bookId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("session_id", sessionId);
        payload.put("book_id", bookId);
        payload.put("user_id", userId);
        call("POST", "/internal/session-owners", bytes(payload));
        invalidateSessionOwner(sessionId);
    }

    public void removeSession(long userId, String sessionId) {
        try {
            call("DELETE", "/internal/session-owners/" + sessionId + "?user_id=" + userId, null);
        } finally {
            invalidateSessionOwner(sessionId);
        }
    }

    public void invalidateSessionOwner(String sessionId) {
        if (redis == null) {
            return;
        }
        try {
            redis.delete(sessionOwnerKey(sessionId));
        } catch (RuntimeException error) {
            metric("gateway_ownership_cache_degraded_total", "operation", "delete");
        }
    }

    private SessionOwner cachedSessionOwner(String key) {
        if (redis == null) {
            return null;
        }
        try {
            String raw = redis.opsForValue().get(key);
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String[] parts = raw.split("\\|", -1);
            if (parts.length != 3) {
                return null;
            }
            return new SessionOwner(Boolean.parseBoolean(parts[0]),
                    parts[1].isBlank() ? null : Long.parseLong(parts[1]),
                    parts[2].isBlank() ? null : Long.parseLong(parts[2]));
        } catch (RuntimeException error) {
            metric("gateway_ownership_cache_degraded_total", "operation", "get");
            return null;
        }
    }

    private void putSessionOwner(String key, SessionOwner owner) {
        put(key, java.util.List.of(Boolean.toString(owner.owned()),
                owner.userId() == null ? "" : owner.userId().toString(),
                owner.bookId() == null ? "" : owner.bookId().toString()));
    }

    private BookOwner cachedBookOwner(String key) {
        if (redis == null) {
            return null;
        }
        try {
            String raw = redis.opsForValue().get(key);
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String[] parts = raw.split("\\|", -1);
            if (parts.length != 2) {
                return null;
            }
            return new BookOwner(Boolean.parseBoolean(parts[0]),
                    parts[1].isBlank() ? null : Long.parseLong(parts[1]));
        } catch (RuntimeException error) {
            metric("gateway_ownership_cache_degraded_total", "operation", "get");
            return null;
        }
    }

    private void put(String key, java.util.List<String> values) {
        if (redis == null) {
            return;
        }
        try {
            redis.opsForValue().set(key, String.join("|", values), Duration.ofSeconds(cacheTtlSeconds));
        } catch (RuntimeException error) {
            metric("gateway_ownership_cache_degraded_total", "operation", "set");
        }
    }

    private void metric(String name, String... tags) {
        if (metrics != null) {
            metrics.counter(name, tags).increment();
        }
    }

    private static String sessionOwnerKey(String sessionId) {
        return "gateway:cache:session-owner:" + sessionId;
    }

    private static String bookOwnerKey(long bookId) {
        return "gateway:cache:book-owner:" + bookId;
    }

    private JsonNode call(String method, String pathAndQuery, byte[] body) {
        if (secret.isBlank()) {
            throw new CoreUnavailableException("内部鉴权密钥未配置");
        }
        byte[] payload = body == null ? new byte[0] : body;
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String signature = HmacSigner.sign(secret, method, pathAndQuery, timestamp, nonce, payload);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header(TS_HEADER, timestamp)
                .header(NONCE_HEADER, nonce)
                .header(SIG_HEADER, signature);
        builder.method(method, payload.length == 0
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(payload));
        try {
            HttpResponse<byte[]> response = http.send(builder.build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() / 100 != 2) {
                throw new CoreUnavailableException("core 内部接口返回 " + response.statusCode());
            }
            return response.body().length == 0 ? json.createObjectNode()
                    : json.readTree(new String(response.body(), StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new CoreUnavailableException("core 内部接口不可用: " + failure.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CoreUnavailableException("core 内部接口调用被中断");
        }
    }

    private byte[] bytes(Map<String, Object> payload) {
        try {
            return json.writeValueAsBytes(payload);
        } catch (RuntimeException error) {
            throw new IllegalStateException("JSON 序列化失败", error);
        }
    }

    public record SessionOwner(boolean owned, Long userId, Long bookId) {
    }

    public record BookOwner(boolean exists, Long ownerUserId) {
    }

    public static class CoreUnavailableException extends RuntimeException {
        public CoreUnavailableException(String message) {
            super(message);
        }
    }
}
