package com.bookfriend.gateway.gateway.upstream;

import com.bookfriend.gateway.common.crypto.Keyring;
import com.bookfriend.gateway.gateway.upstream.model.UpstreamChannelRow;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Blocking JDK {@link HttpClient} per upstream channel. The response body is returned as a raw
 * stream so SSE events can be relayed byte-for-byte without aggregation.
 */
@Component
public class UpstreamClient {

    private final UpstreamProperties properties;
    private final Keyring keyring;
    private final Map<Long, HttpClient> clients = new ConcurrentHashMap<>();

    public UpstreamClient(UpstreamProperties properties, Keyring keyring) {
        this.properties = properties;
        this.keyring = keyring;
    }

    public UpstreamResponse send(
            UpstreamChannelRow channel, byte[] body, boolean stream, String traceId, String requestId)
            throws IOException, InterruptedException {
        String apiKey = keyring.decrypt(channel.getApiKeyKid(), channel.getApiKeyCiphertext());
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(chatCompletionsUri(channel.getBaseUrl())))
                .timeout(Duration.ofMillis(properties.getFirstByteTimeoutMs()))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .header("X-Trace-Id", traceId)
                .header("X-Request-Id", requestId)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpClient client = clients.computeIfAbsent(
                channel.getId(),
                id -> HttpClient.newBuilder()
                        .connectTimeout(Duration.ofMillis(properties.getConnectTimeoutMs()))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build());
        HttpResponse<java.io.InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        return new UpstreamResponse(response.statusCode(), response.headers(), response.body());
    }

    static String chatCompletionsUri(String baseUrl) {
        String trimmed = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return trimmed + "/chat/completions";
    }

    @PreDestroy
    void close() {
        clients.values().forEach(HttpClient::close);
        clients.clear();
    }

    /** Upstream response head plus an unread body stream; close it to release the connection. */
    public record UpstreamResponse(int status, HttpHeaders headers, java.io.InputStream body) {

        public String header(String name) {
            return headers.firstValue(name).orElse(null);
        }

        public void closeQuietly() {
            try {
                body.close();
            } catch (IOException ignored) {
            }
        }

        public byte[] readAllBounded(int maxBytes) throws IOException {
            try (java.io.InputStream in = body) {
                byte[] bytes = in.readNBytes(maxBytes + 1);
                if (bytes.length > maxBytes) {
                    throw new IOException("upstream response exceeds " + maxBytes + " bytes");
                }
                return bytes;
            }
        }
    }
}
