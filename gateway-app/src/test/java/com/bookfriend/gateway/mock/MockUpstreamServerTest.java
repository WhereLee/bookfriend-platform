package com.bookfriend.gateway.mock;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Fault-injection control API of the local mock upstream (used by D-layer load tests). */
class MockUpstreamServerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private MockUpstreamServer server;
    private String baseUrl;

    @BeforeEach
    void start() throws Exception {
        server = MockUpstreamServer.ofPort(0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stop() {
        server.stop();
    }

    @Test
    void controlEndpointUpdatesStateAndRequiresControlKey() throws Exception {
        HttpResponse<String> unauthorized = send(get("/__mock/control")
                .header("X-Mock-Control-Key", "wrong")
                .GET()
                .build());
        assertThat(unauthorized.statusCode()).isEqualTo(403);

        HttpResponse<String> initial = send(get("/__mock/control")
                .header("X-Mock-Control-Key", "Bearer " + MockUpstreamServer.DEFAULT_API_KEY)
                .GET()
                .build());
        assertThat(initial.statusCode()).isEqualTo(200);
        JsonNode state = MAPPER.readTree(initial.body());
        assertThat(state.get("ttftMs").asInt()).isZero();
        assertThat(state.get("forceStatus").asInt()).isZero();
        assertThat(state.get("abortAfterChunks").asInt()).isZero();

        HttpResponse<String> updated = send(postControl("{\"ttftMs\":25,\"chunkIntervalMs\":5,\"includeUsage\":false,"
                + "\"forceStatus\":429,\"abortAfterChunks\":2}"));
        assertThat(updated.statusCode()).isEqualTo(200);
        JsonNode after = MAPPER.readTree(updated.body());
        assertThat(after.get("ttftMs").asInt()).isEqualTo(25);
        assertThat(after.get("chunkIntervalMs").asInt()).isEqualTo(5);
        assertThat(after.get("includeUsage").asBoolean()).isFalse();
        assertThat(after.get("forceStatus").asInt()).isEqualTo(429);
        assertThat(after.get("abortAfterChunks").asInt()).isEqualTo(2);
    }

    @Test
    void forceStatusReturnsInjectedErrorAndCanBeReset() throws Exception {
        assertThat(send(postControl("{\"forceStatus\":429}")).statusCode()).isEqualTo(200);
        HttpResponse<String> limited = send(completions("{\"model\":\"bf-mock-1\",\"stream\":false,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
        assertThat(limited.statusCode()).isEqualTo(429);
        JsonNode error = MAPPER.readTree(limited.body()).get("error");
        assertThat(error.get("code").asText()).isEqualTo("rate_limit_exceeded");

        assertThat(send(postControl("{\"forceStatus\":0}")).statusCode()).isEqualTo(200);
        HttpResponse<String> ok = send(completions("{\"model\":\"bf-mock-1\",\"stream\":false,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(MAPPER.readTree(ok.body()).get("usage").get("prompt_tokens").asInt())
                .isEqualTo(17);
    }

    @Test
    void abortAfterChunksTruncatesStreamWithoutDone() throws Exception {
        assertThat(send(postControl("{\"abortAfterChunks\":1}")).statusCode()).isEqualTo(200);
        HttpResponse<String> truncated = send(completions("{\"model\":\"bf-mock-1\",\"stream\":true,"
                + "\"stream_options\":{\"include_usage\":true},"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
        assertThat(truncated.statusCode()).isEqualTo(200);
        assertThat(truncated.body()).doesNotContain("[DONE]").doesNotContain("Mock ");

        assertThat(send(postControl("{\"abortAfterChunks\":0}")).statusCode()).isEqualTo(200);
        HttpResponse<String> complete = send(completions("{\"model\":\"bf-mock-1\",\"stream\":true,"
                + "\"stream_options\":{\"include_usage\":true},"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"));
        assertThat(complete.statusCode()).isEqualTo(200);
        assertThat(complete.body()).contains("Mock ").contains("\"usage\"").contains("[DONE]");
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder().uri(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(5));
    }

    private HttpRequest postControl(String body) {
        return HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/__mock/control"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("X-Mock-Control-Key", "Bearer " + MockUpstreamServer.DEFAULT_API_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
    }

    private HttpRequest completions(String body) {
        return HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + MockUpstreamServer.DEFAULT_API_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
    }

    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
