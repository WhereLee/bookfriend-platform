package com.bookfriend.foundation.core.internal;

import com.bookfriend.foundation.common.HmacSigner;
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
import tools.jackson.databind.json.JsonMapper;

@Component
public class PythonImportClient {


    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private final String baseUrl;
    private final String secret;

    public PythonImportClient(@Value("${bookfriend.python.base-url:}") String baseUrl,
                              @Value("${bookfriend.internal.secret:}") String secret) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.secret = secret;
    }

    public boolean enabled() {
        return !baseUrl.isBlank();
    }

    public String importBook(long uploadId, long bookId, String storagePath, String sha256,
                             String title, long ownerUserId) throws IOException, InterruptedException {
        if (!enabled()) {
            throw new IllegalStateException("bookfriend.python.base-url 未配置");
        }
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("BOOKFRIEND_INTERNAL_AUTH_SECRET 未配置，禁止未签名调用");
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("upload_id", uploadId);
        payload.put("book_id", bookId);
        payload.put("storage_path", nullToEmpty(storagePath));
        payload.put("sha256", nullToEmpty(sha256));
        payload.put("title", nullToEmpty(title));
        payload.put("owner_user_id", ownerUserId);
        byte[] bytes = JSON.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
        String target = "/internal/books/import";
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        String signature = HmacSigner.sign(secret, "POST", target, timestamp, nonce, bytes);
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + target))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header(InternalHmacFilter.TS_HEADER, timestamp)
                .header(InternalHmacFilter.NONCE_HEADER, nonce)
                .header(InternalHmacFilter.SIG_HEADER, signature)
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("import 调用失败 status=" + response.statusCode());
        }
        return response.body();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
