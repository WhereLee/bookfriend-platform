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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;

/**
 * Blocking JDK {@link HttpClient} per upstream channel. The response body is returned as a raw
 * stream so SSE events can be relayed byte-for-byte without aggregation.
 */
@Component
public class UpstreamClient {

    /**
     * MONEY-4: non-streaming bodies are read on a worker thread under a hard deadline. The JDK
     * HttpClient only bounds the wait for response headers, so a slow-drip body would otherwise
     * hold the request (and its frozen funds) forever.
     */
    private static final ExecutorService BODY_READERS = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "upstream-body-reader");
        thread.setDaemon(true);
        return thread;
    });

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

        /**
         * Same as {@link #readAllBounded(int)} but bounded by {@code timeoutMs}; on timeout the
         * connection is closed and an {@link IOException} is raised so the caller releases the hold.
         */
        public byte[] readAllBounded(int maxBytes, long timeoutMs) throws IOException {
            Future<byte[]> future = BODY_READERS.submit(() -> readAllBounded(maxBytes));
            try {
                return future.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                closeQuietly();
                throw new IOException("upstream body read timed out after " + timeoutMs + " ms");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException io) {
                    throw io;
                }
                throw new IOException("upstream body read failed", cause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                closeQuietly();
                throw new IOException("upstream body read interrupted", e);
            }
        }
    }
}
