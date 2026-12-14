package com.bookfriend.foundation.gateway;

import com.bookfriend.foundation.common.HmacSigner;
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
import org.springframework.beans.factory.annotation.Value;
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

    public CoreInternalClient(JsonMapper json,
                              org.springframework.core.env.Environment environment,
                              @Value("${bookfriend.gateway.commerce-base-url:http://commerce-core:8081}") String baseUrl,
                              @Value("${bookfriend.gateway.context-secret:}") String secret) {
        this.json = json;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.secret = secret == null ? "" : secret;
        if (environment.matchesProfiles("prod") && InternalSecrets.isDevPlaceholder(this.secret)) {
            throw InternalSecrets.prodGuardFailure();
        }
    }

    public SessionOwner sessionOwner(String sessionId) {
        JsonNode body = call("GET", "/internal/session-owners/" + sessionId, null);
        return new SessionOwner(body.path("owned").asBoolean(false),
                body.hasNonNull("user_id") ? body.get("user_id").asLong() : null,
                body.hasNonNull("book_id") ? body.get("book_id").asLong() : null);
    }

    public BookOwner bookOwner(long bookId) {
        JsonNode body = call("GET", "/internal/books/" + bookId, null);
        return new BookOwner(body.path("exists").asBoolean(false),
                body.hasNonNull("owner_user_id") ? body.get("owner_user_id").asLong() : null);
    }

    public void registerSession(long userId, String sessionId, long bookId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("session_id", sessionId);
        payload.put("book_id", bookId);
        payload.put("user_id", userId);
        call("POST", "/internal/session-owners", bytes(payload));
    }

    public void removeSession(long userId, String sessionId) {
        call("DELETE", "/internal/session-owners/" + sessionId + "?user_id=" + userId, null);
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
