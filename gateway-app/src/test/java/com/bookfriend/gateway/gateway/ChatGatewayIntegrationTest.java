package com.bookfriend.gateway.gateway;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.billing.mapper.CreditPackMapper;
import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.model.CreditPackRow;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.common.crypto.Keyring;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.gateway.upstream.mapper.UpstreamChannelMapper;
import com.bookfriend.gateway.gateway.upstream.model.UpstreamChannelRow;
import com.bookfriend.gateway.metering.mapper.PricingRuleMapper;
import com.bookfriend.gateway.metering.model.PricingRuleRow;
import com.bookfriend.gateway.metering.service.PricingService;
import com.bookfriend.gateway.notify.service.NotificationService;
import com.bookfriend.gateway.support.DbCleanup;
import com.bookfriend.gateway.support.StubUpstream;
import com.bookfriend.gateway.wallet.model.Bucket;
import com.bookfriend.gateway.wallet.service.WalletService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.OutputStream;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * End-to-end gateway contract tests: real HTTP gateway + real MySQL/Redis + programmable upstream
 * stub. Usage numbers and byte frames are independent literals, never derived from production code.
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class ChatGatewayIntegrationTest {

    private static final String USER_PASSWORD = "Reader#Passw0rd";
    private static final String UPSTREAM_KEY = "stub-upstream-key";
    private static final long INPUT_PRICE = 2_000_000L;
    private static final long OUTPUT_PRICE = 8_000_000L;
    private static final long INITIAL_GRANT = 100_000_000L;

    private static final String COMPLETION_JSON =
            "{\"id\":\"chatcmpl-it-1\",\"object\":\"chat.completion\",\"created\":1735600000,"
                    + "\"model\":\"m\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                    + "\"content\":\"hello from stub\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":31,\"completion_tokens\":12,\"total_tokens\":43},"
                    + "\"x_custom\":\"kept\"}";

    private static final String SSE_ROLE =
            "data: {\"id\":\"chatcmpl-s\",\"object\":\"chat.completion.chunk\",\"created\":1735600000,"
                    + "\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"},"
                    + "\"finish_reason\":null}]}\n\n";
    private static final String SSE_CONTENT_1 =
            "data: {\"id\":\"chatcmpl-s\",\"object\":\"chat.completion.chunk\",\"created\":1735600000,"
                    + "\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"你好，\"},"
                    + "\"finish_reason\":null}]}\n\n";
    private static final String SSE_CONTENT_2 =
            "data: {\"id\":\"chatcmpl-s\",\"object\":\"chat.completion.chunk\",\"created\":1735600000,"
                    + "\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"world\"},"
                    + "\"finish_reason\":null}]}\n\n";
    private static final String SSE_FINISH =
            "data: {\"id\":\"chatcmpl-s\",\"object\":\"chat.completion.chunk\",\"created\":1735600000,"
                    + "\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n";
    private static final String SSE_USAGE =
            "data: {\"id\":\"chatcmpl-s\",\"object\":\"chat.completion.chunk\",\"created\":1735600000,"
                    + "\"model\":\"m\",\"choices\":[],\"usage\":{\"prompt_tokens\":41,\"completion_tokens\":13,"
                    + "\"total_tokens\":54}}\n\n";
    private static final String SSE_DONE = "data: [DONE]\n\n";
    private static final String SSE_TOOL_1 =
            "data: {\"id\":\"chatcmpl-t\",\"object\":\"chat.completion.chunk\",\"created\":1735600000,"
                    + "\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,"
                    + "\"id\":\"call_it_1\",\"type\":\"function\",\"function\":{\"name\":\"search_text\","
                    + "\"arguments\":\"{\\\"que\"}}]},\"finish_reason\":null}]}\n\n";
    private static final String SSE_TOOL_2 =
            "data: {\"id\":\"chatcmpl-t\",\"object\":\"chat.completion.chunk\",\"created\":1735600000,"
                    + "\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,"
                    + "\"function\":{\"arguments\":\"ry\\\":\\\"风筝\\\"}\"}}]},\"finish_reason\":null}]}\n\n";
    private static final String SSE_TOOL_FINISH =
            "data: {\"id\":\"chatcmpl-t\",\"object\":\"chat.completion.chunk\",\"created\":1735600000,"
                    + "\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    Keyring keyring;

    @Autowired
    UpstreamChannelMapper channelMapper;

    @Autowired
    PricingRuleMapper pricingRuleMapper;

    @Autowired
    WalletService walletService;

    @Autowired
    PlanMapper planMapper;

    @Autowired
    CreditPackMapper creditPackMapper;

    @Autowired
    NotificationService notificationService;

    @Autowired
    PricingService pricingService;

    @Autowired
    TransactionTemplate transactionTemplate;

    @Autowired
    ObjectMapper objectMapper;

    private StubUpstream stub;
    private long channelId;
    private long userId;
    private long tokenId;
    private String rawToken;
    private String accessToken;
    private String model;

    @AfterEach
    void tearDown() {
        if (stub != null) {
            stub.close();
        }
        if (channelId > 0) {
            jdbc.update("DELETE FROM upstream_channels WHERE id = ?", channelId);
        }
        if (model != null) {
            jdbc.update("DELETE FROM pricing_rules WHERE model = ?", model);
        }
        if (userId > 0) {
            DbCleanup.deleteUser(jdbc, userId);
        }
    }

    @Test
    void nonStreamingRelaysUpstreamBytesAndRecordsUsage() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(exchange, 200, COMPLETION_JSON, Map.of()));
        String payload = "{\"model\":\"" + model + "\",\"stream\":false,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}],\"x_extra\":{\"keep\":true}}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        assertThat(response.body()).isEqualTo(COMPLETION_JSON);
        String requestId =
                response.headers().firstValue("X-BookFriend-Request-Id").orElse("");
        assertThat(requestId).matches("bfreq_[0-9a-f]{26}");
        String traceId = response.headers().firstValue("X-Trace-Id").orElse("");
        assertThat(traceId).matches("[0-9a-f]{32}");

        assertThat(stub.requests()).hasSize(1);
        StubUpstream.CapturedRequest captured = stub.requests().get(0);
        assertThat(captured.method()).isEqualTo("POST");
        assertThat(captured.header("authorization")).isEqualTo("Bearer " + UPSTREAM_KEY);
        assertThat(captured.header("content-type")).startsWith("application/json");
        assertThat(captured.header("x-trace-id")).isEqualTo(traceId);
        assertThat(captured.bodyText()).isEqualTo(payload);

        Map<String, Object> row = chatRequest(requestId);
        assertThat(row.get("status")).isEqualTo("COMPLETED");
        assertThat(row.get("settle_status")).isEqualTo("SETTLED");
        assertThat(row.get("usage_source")).isEqualTo("UPSTREAM");
        assertThat(((Number) row.get("prompt_tokens")).intValue()).isEqualTo(31);
        assertThat(((Number) row.get("completion_tokens")).intValue()).isEqualTo(12);
        assertThat(((Number) row.get("hold_micros")).longValue()).isPositive();
        assertThat(((Number) row.get("cost_micros")).longValue()).isEqualTo(158L);
        assertThat(((Number) row.get("input_unit_price")).longValue()).isEqualTo(INPUT_PRICE);
        assertThat(((Number) row.get("output_unit_price")).longValue()).isEqualTo(OUTPUT_PRICE);
        assertThat(row.get("price_rule_id")).isNotNull();
        assertThat(row.get("estimator_version")).isEqualTo("v1");
        Map<String, Object> walletAfter = jdbc.queryForMap("SELECT * FROM wallets WHERE user_id = ?", userId);
        assertThat(((Number) walletAfter.get("sub_balance_micros")).longValue()).isEqualTo(INITIAL_GRANT - 158L);
        assertThat(((Number) walletAfter.get("sub_held_micros")).longValue()).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM holds WHERE request_id = ?", String.class, requestId))
                .isEqualTo("SETTLED");
        assertThat(row.get("model")).isEqualTo(model);
        assertThat(((Number) row.get("user_id")).longValue()).isEqualTo(userId);
        assertThat(((Number) row.get("token_id")).longValue()).isEqualTo(tokenId);
        assertThat(((Number) row.get("upstream_channel_id")).longValue()).isEqualTo(channelId);
        assertThat(((Number) row.get("upstream_http_status")).intValue()).isEqualTo(200);
        assertThat(((Number) row.get("total_ms")).intValue()).isGreaterThanOrEqualTo(0);
        assertThat(((Number) row.get("ttft_ms")).intValue()).isGreaterThanOrEqualTo(0);
        assertThat(row.get("error_code")).isNull();
        assertThat(row.get("finished_at")).isNotNull();
    }

    @Test
    void clientFeatureHeaderIsStoredAsBoundedLabel() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(exchange, 200, COMPLETION_JSON, Map.of()));
        String payload = "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        HttpResponse<String> tagged = postJson(
                port, "/v1/chat/completions", rawToken, payload, Map.of("X-BF-Client-Feature", "memory-extract"));
        assertThat(tagged.statusCode()).isEqualTo(200);
        String taggedId = tagged.headers().firstValue("X-BookFriend-Request-Id").orElse("");
        assertThat(chatRequest(taggedId).get("client_feature")).isEqualTo("memory-extract");

        HttpResponse<String> rejectedLabel = postJson(
                port,
                "/v1/chat/completions",
                rawToken,
                payload,
                Map.of("X-BF-Client-Feature", "bad value with spaces"));
        assertThat(rejectedLabel.statusCode()).isEqualTo(200);
        String rejectedId =
                rejectedLabel.headers().firstValue("X-BookFriend-Request-Id").orElse("");
        assertThat(chatRequest(rejectedId).get("client_feature")).isNull();
    }

    @Test
    void streamingRelaysEveryEventVerbatimWhenClientAsksForUsage() throws Exception {
        String frames = SSE_ROLE + SSE_CONTENT_1 + SSE_CONTENT_2 + SSE_FINISH + SSE_USAGE + SSE_DONE;
        setUp((exchange, body) -> {
            StubUpstream.startSse(exchange);
            try (OutputStream out = exchange.getResponseBody()) {
                StubUpstream.writeSse(out, frames);
            }
        });
        String payload = "{\"model\":\"" + model + "\",\"stream\":true,"
                + "\"stream_options\":{\"include_usage\":true},"
                + "\"temperature\":0.3,\"messages\":[{\"role\":\"user\",\"content\":\"讲个故事\"}]}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-cache");
        assertThat(response.headers().firstValue("X-Accel-Buffering")).contains("no");
        assertThat(response.body()).isEqualTo(frames);
        String requestId =
                response.headers().firstValue("X-BookFriend-Request-Id").orElse("");
        assertThat(requestId).matches("bfreq_[0-9a-f]{26}");
        assertThat(stub.requests()).hasSize(1);
        assertThat(stub.requests().get(0).bodyText()).isEqualTo(payload);

        Map<String, Object> row = chatRequest(requestId);
        assertThat(row.get("status")).isEqualTo("COMPLETED");
        assertThat(row.get("usage_source")).isEqualTo("UPSTREAM");
        assertThat(((Number) row.get("prompt_tokens")).intValue()).isEqualTo(41);
        assertThat(((Number) row.get("completion_tokens")).intValue()).isEqualTo(13);
        assertThat(((Number) row.get("ttft_ms")).intValue()).isGreaterThanOrEqualTo(0);
        assertThat(row.get("stream")).isEqualTo(true);
    }

    @Test
    void streamingWithoutClientUsageSwallowsInjectedUsageFrame() throws Exception {
        String frames = SSE_ROLE + SSE_CONTENT_1 + SSE_CONTENT_2 + SSE_FINISH + SSE_USAGE + SSE_DONE;
        setUp((exchange, body) -> {
            StubUpstream.startSse(exchange);
            try (OutputStream out = exchange.getResponseBody()) {
                StubUpstream.writeSse(out, frames);
            }
        });
        String payload = "{\"model\":\"" + model + "\",\"stream\":true,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"讲个故事\"}]}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(SSE_ROLE + SSE_CONTENT_1 + SSE_CONTENT_2 + SSE_FINISH + SSE_DONE);
        assertThat(stub.requests()).hasSize(1);
        JsonNode forwarded = objectMapper.readTree(stub.requests().get(0).body());
        assertThat(forwarded.get("stream_options").get("include_usage").asBoolean())
                .isTrue();
        assertThat(forwarded.get("model").asText()).isEqualTo(model);

        String requestId =
                response.headers().firstValue("X-BookFriend-Request-Id").orElse("");
        Map<String, Object> row = chatRequest(requestId);
        assertThat(row.get("status")).isEqualTo("COMPLETED");
        assertThat(row.get("usage_source")).isEqualTo("UPSTREAM");
        assertThat(((Number) row.get("prompt_tokens")).intValue()).isEqualTo(41);
        assertThat(((Number) row.get("completion_tokens")).intValue()).isEqualTo(13);
    }

    @Test
    void toolCallDeltasAreForwardedUntouched() throws Exception {
        String frames = SSE_ROLE + SSE_TOOL_1 + SSE_TOOL_2 + SSE_TOOL_FINISH + SSE_DONE;
        setUp((exchange, body) -> {
            StubUpstream.startSse(exchange);
            try (OutputStream out = exchange.getResponseBody()) {
                StubUpstream.writeSse(out, frames);
            }
        });
        String payload = "{\"model\":\"" + model + "\",\"stream\":true,"
                + "\"stream_options\":{\"include_usage\":true},"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"查一下风筝\"}],"
                + "\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"search_text\","
                + "\"description\":\"在原著中检索\",\"parameters\":{\"type\":\"object\","
                + "\"properties\":{\"query\":{\"type\":\"string\"}}}}}],"
                + "\"tool_choice\":\"auto\",\"parallel_tool_calls\":true}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(frames);
        assertThat(stub.requests()).hasSize(1);
        assertThat(stub.requests().get(0).bodyText()).isEqualTo(payload);
        Map<String, Object> row = chatRequest(
                response.headers().firstValue("X-BookFriend-Request-Id").orElse(""));
        assertThat(row.get("status")).isEqualTo("COMPLETED");
        assertThat(row.get("settle_status")).isEqualTo("SETTLED");
        assertThat(row.get("usage_source")).isEqualTo("ESTIMATED");
        assertThat(((Number) row.get("completion_tokens")).intValue()).isEqualTo(5);
        assertThat(((Number) row.get("prompt_tokens")).intValue()).isPositive();
        assertThat(((Number) row.get("cost_micros")).longValue()).isPositive();
    }

    @Test
    void truncatedUpstreamStreamYieldsSseErrorFrameAndFailedRecord() throws Exception {
        String partial = SSE_ROLE + SSE_CONTENT_1;
        setUp((exchange, body) -> {
            StubUpstream.startSse(exchange);
            try (OutputStream out = exchange.getResponseBody()) {
                StubUpstream.writeSse(out, partial);
            }
        });
        String payload = "{\"model\":\"" + model + "\",\"stream\":true,"
                + "\"stream_options\":{\"include_usage\":true},"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(200);
        String expectedError = "data: {\"error\":{\"message\":\"上游模型服务暂时不可用\",\"type\":\"api_error\","
                + "\"code\":\"UPSTREAM_ERROR\",\"param\":null}}\n\n";
        assertThat(response.body()).isEqualTo(partial + expectedError);
        Map<String, Object> row = chatRequest(
                response.headers().firstValue("X-BookFriend-Request-Id").orElse(""));
        assertThat(row.get("status")).isEqualTo("UPSTREAM_FAILED");
        assertThat(row.get("error_code")).isEqualTo("UPSTREAM_ERROR");
        assertThat(row.get("settle_status")).isEqualTo("SETTLED");
        assertThat(row.get("usage_source")).isEqualTo("ESTIMATED");
        assertThat(((Number) row.get("completion_tokens")).intValue()).isEqualTo(3);
        assertThat(((Number) row.get("cost_micros")).longValue()).isPositive();
    }

    @Test
    void upstream429MapsToRateLimitedWithRetryAfter() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(
                exchange, 429, "{\"error\":{\"message\":\"too many requests\"}}", Map.of("Retry-After", "7")));
        String payload =
                "{\"model\":\"" + model + "\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(429);
        assertThat(response.headers().firstValue("Retry-After")).contains("7");
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        JsonNode error = json(response.body()).get("error");
        assertThat(error.get("code").asText()).isEqualTo("RATE_LIMITED");
        assertThat(error.get("type").asText()).isEqualTo("rate_limit_error");
        assertThat(error.has("param")).isTrue();
        assertThat(response.body()).doesNotContain("too many requests");
        assertThat(stub.requests()).hasSize(2);

        Map<String, Object> row = latestChatRequest();
        assertThat(row.get("status")).isEqualTo("UPSTREAM_FAILED");
        assertThat(row.get("error_code")).isEqualTo("RATE_LIMITED");
        assertThat(((Number) row.get("upstream_http_status")).intValue()).isEqualTo(429);
    }

    @Test
    void upstream5xxRetriesOnceThenMapsToBadGateway() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(exchange, 500, "{\"error\":{\"message\":\"boom\"}}", Map.of()));
        String payload = "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(502);
        JsonNode error = json(response.body()).get("error");
        assertThat(error.get("code").asText()).isEqualTo("UPSTREAM_ERROR");
        assertThat(error.get("type").asText()).isEqualTo("api_error");
        assertThat(stub.requests()).hasSize(2);
        Map<String, Object> row = latestChatRequest();
        assertThat(row.get("status")).isEqualTo("UPSTREAM_FAILED");
        assertThat(row.get("error_code")).isEqualTo("UPSTREAM_ERROR");
        assertThat(((Number) row.get("upstream_http_status")).intValue()).isEqualTo(500);
    }

    @Test
    void upstreamContextWindowErrorMapsToDocumentedCode() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(
                exchange,
                400,
                "{\"error\":{\"message\":\"This model's maximum context length is 8192 tokens\","
                        + "\"code\":\"context_length_exceeded\"}}",
                Map.of()));
        String payload = "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(400);
        JsonNode error = json(response.body()).get("error");
        assertThat(error.get("code").asText()).isEqualTo("CONTEXT_WINDOW_EXCEEDED");
        assertThat(error.get("type").asText()).isEqualTo("invalid_request_error");
        assertThat(error.get("message").asText()).contains("maximum context length");
        assertThat(stub.requests()).hasSize(1);
        Map<String, Object> row = latestChatRequest();
        assertThat(row.get("error_code")).isEqualTo("CONTEXT_WINDOW_EXCEEDED");
        assertThat(((Number) row.get("upstream_http_status")).intValue()).isEqualTo(400);
    }

    @Test
    void upstreamAuthFailureIsHiddenBehindBadGateway() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(
                exchange, 401, "{\"error\":{\"message\":\"Incorrect API key provided: sk-secret-123\"}}", Map.of()));
        String payload = "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(response.body()).contains("UPSTREAM_ERROR").doesNotContain("sk-secret-123", "Incorrect API key");
        assertThat(stub.requests()).hasSize(1);
    }

    @Test
    void unknownModelAndInvalidBodyAreRejectedBeforeAdmission() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(exchange, 200, COMPLETION_JSON, Map.of()));

        HttpResponse<String> unknownModel = postJson(
                port,
                "/v1/chat/completions",
                rawToken,
                "{\"model\":\"model-that-does-not-exist\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertThat(unknownModel.statusCode()).isEqualTo(404);
        JsonNode notFound = json(unknownModel.body()).get("error");
        assertThat(notFound.get("code").asText()).isEqualTo("MODEL_NOT_FOUND");
        assertThat(notFound.get("type").asText()).isEqualTo("invalid_request_error");

        HttpResponse<String> invalid =
                postJson(port, "/v1/chat/completions", rawToken, "{\"model\":\"" + model + "\",\"messages\":[]}");
        assertThat(invalid.statusCode()).isEqualTo(400);
        assertThat(json(invalid.body()).get("error").get("code").asText()).isEqualTo("INVALID_REQUEST");

        HttpResponse<String> notJson = postJson(port, "/v1/chat/completions", rawToken, "not json");
        assertThat(notJson.statusCode()).isEqualTo(400);
        assertThat(json(notJson.body()).get("error").get("code").asText()).isEqualTo("INVALID_REQUEST");

        Integer rows =
                jdbc.queryForObject("SELECT COUNT(*) FROM chat_requests WHERE user_id = ?", Integer.class, userId);
        assertThat(rows).isZero();
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void v1ErrorsUseOpenAiEnvelopeAndUnauthenticatedIsRejected() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(exchange, 200, COMPLETION_JSON, Map.of()));

        HttpResponse<String> missing = get(port, "/v1/models", null, "0123456789abcdef0123456789abcdef");
        assertThat(missing.statusCode()).isEqualTo(401);
        JsonNode missingError = json(missing.body()).get("error");
        assertThat(missingError.get("code").asText()).isEqualTo("TOKEN_INVALID");
        assertThat(missingError.get("type").asText()).isEqualTo("authentication_error");
        assertThat(missingError.has("param")).isTrue();
        assertThat(missing.body()).doesNotContain("traceId");
        assertThat(missing.headers().firstValue("X-Trace-Id")).contains("0123456789abcdef0123456789abcdef");

        HttpResponse<String> badToken = get(port, "/v1/models", "sk-bf-" + "x".repeat(43), null);
        assertThat(badToken.statusCode()).isEqualTo(401);
        assertThat(json(badToken.body()).get("error").get("code").asText()).isEqualTo("TOKEN_INVALID");
    }

    @Test
    void modelsEndpointListsModelsWithContextMetadata() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(exchange, 200, COMPLETION_JSON, Map.of()));

        HttpResponse<String> list = get(port, "/v1/models", rawToken, null);
        assertThat(list.statusCode()).isEqualTo(200);
        JsonNode body = json(list.body());
        assertThat(body.get("object").asText()).isEqualTo("list");
        JsonNode item = null;
        for (JsonNode candidate : body.get("data")) {
            if (candidate.get("id").asText().equals(model)) {
                item = candidate;
            }
        }
        assertThat(item).isNotNull();
        assertThat(item.get("object").asText()).isEqualTo("model");
        assertThat(item.get("owned_by").asText()).isEqualTo("stub");
        assertThat(item.get("context_window").asInt()).isEqualTo(8192);
        assertThat(item.get("max_output_tokens").asInt()).isEqualTo(1024);
        assertThat(item.get("display_name").asText()).isEqualTo("IT Model");
        assertThat(item.get("allowed").asBoolean()).isTrue();

        HttpResponse<String> single = get(port, "/v1/models/" + model, rawToken, null);
        assertThat(single.statusCode()).isEqualTo(200);
        assertThat(json(single.body()).get("id").asText()).isEqualTo(model);

        HttpResponse<String> missing = get(port, "/v1/models/nope-model", rawToken, null);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(json(missing.body()).get("error").get("code").asText()).isEqualTo("MODEL_NOT_FOUND");
    }

    @Test
    void circuitBreakerOpensAfterRepeatedFailuresAndShortCircuits() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(exchange, 500, "{\"error\":{\"message\":\"boom\"}}", Map.of()));
        String payload = "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        HttpResponse<String> first = postJson(port, "/v1/chat/completions", rawToken, payload);
        HttpResponse<String> second = postJson(port, "/v1/chat/completions", rawToken, payload);
        assertThat(first.statusCode()).isEqualTo(502);
        assertThat(second.statusCode()).isEqualTo(502);
        int hitsAfterOpen = stub.requests().size();
        assertThat(hitsAfterOpen).isEqualTo(3);

        HttpResponse<String> third = postJson(port, "/v1/chat/completions", rawToken, payload);
        assertThat(third.statusCode()).isEqualTo(502);
        assertThat(json(third.body()).get("error").get("code").asText()).isEqualTo("UPSTREAM_ERROR");
        assertThat(stub.requests()).hasSize(hitsAfterOpen);

        // AUTH-8: authenticated callers can still scrape; anonymous access is rejected.
        assertThat(get(port, "/actuator/prometheus", null).statusCode()).isIn(401, 403);
        HttpResponse<String> prometheus = get(port, "/actuator/prometheus", rawToken, null);
        assertThat(prometheus.statusCode()).isEqualTo(200);
        assertThat(prometheus.body()).contains("jvm_memory_used_bytes");
        assertThat(prometheus.body()).contains("resilience4j_circuitbreaker");
    }

    @Test
    void acceptEventStreamStillReceivesJsonErrorEnvelopes() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(exchange, 200, COMPLETION_JSON, Map.of()));
        jdbc.update("UPDATE wallets SET sub_balance_micros = 0 WHERE user_id = ?", userId);
        String payload = "{\"model\":\"" + model + "\",\"stream\":true,\"max_tokens\":16,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        HttpResponse<String> insufficient =
                postJson(port, "/v1/chat/completions", rawToken, payload, Map.of("Accept", "text/event-stream"));
        assertThat(insufficient.statusCode()).isEqualTo(402);
        assertThat(insufficient.headers().firstValue("Content-Type").orElse("")).contains("application/json");
        JsonNode error = json(insufficient.body()).get("error");
        assertThat(error.get("code").asText()).isEqualTo("INSUFFICIENT_BALANCE");

        HttpResponse<String> unknownModel = postJson(
                port,
                "/v1/chat/completions",
                rawToken,
                "{\"model\":\"model-that-does-not-exist\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                Map.of("Accept", "text/event-stream"));
        assertThat(unknownModel.statusCode()).isEqualTo(404);
        assertThat(json(unknownModel.body()).get("error").get("code").asText()).isEqualTo("MODEL_NOT_FOUND");
    }

    @Test
    void insufficientBalanceCarriesTopUpUpgradeAndWaitResetActions() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(exchange, 200, COMPLETION_JSON, Map.of()));
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String packCode = "qkpack-" + suffix;
        String currentPlanCode = "qkplan-cur-" + suffix;
        String otherPlanCode = "qkplan-other-" + suffix;
        try {
            CreditPackRow pack = new CreditPackRow();
            pack.setCode(packCode);
            pack.setName("应急额度包");
            pack.setPriceCents(1000L);
            pack.setIncludedMicros(2_000_000L);
            pack.setStatus("ACTIVE");
            pack.setCreatedAt(Instant.now());
            creditPackMapper.insert(pack);
            PlanRow current = insertPlan(currentPlanCode, "当前套餐");
            insertPlan(otherPlanCode, "升级套餐");
            Instant periodStart = Instant.now().minusSeconds(86_400).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            Instant periodEnd = Instant.now().plusSeconds(5 * 86_400).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            jdbc.update(
                    "INSERT INTO subscriptions (user_id, plan_id, status, period_start, period_end, auto_renew, "
                            + "created_at, updated_at) VALUES (?, ?, 'ACTIVE', ?, ?, 0, ?, ?)",
                    userId,
                    current.getId(),
                    java.sql.Timestamp.from(periodStart),
                    java.sql.Timestamp.from(periodEnd),
                    java.sql.Timestamp.from(Instant.now()),
                    java.sql.Timestamp.from(Instant.now()));
            jdbc.update("UPDATE wallets SET sub_balance_micros = 0, pack_balance_micros = 0 WHERE user_id = ?", userId);
            String payload = "{\"model\":\"" + model
                    + "\",\"stream\":false,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

            HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);
            assertThat(response.statusCode()).isEqualTo(402);
            JsonNode error = json(response.body()).get("error");
            assertThat(error.get("code").asText()).isEqualTo("INSUFFICIENT_BALANCE");
            JsonNode actions = error.get("actions");
            assertThat(actions.isArray()).isTrue();
            assertThat(actions).hasSize(3);
            boolean topUp = false;
            boolean upgrade = false;
            boolean waitReset = false;
            for (JsonNode action : actions) {
                switch (action.get("type").asText()) {
                    case "TOP_UP" -> {
                        assertThat(action.get("productCodes").toString()).contains(packCode);
                        assertThat(action.has("planCodes")).isFalse();
                        topUp = true;
                    }
                    case "UPGRADE" -> {
                        assertThat(action.get("planCodes").toString())
                                .contains(otherPlanCode)
                                .doesNotContain(currentPlanCode);
                        upgrade = true;
                    }
                    case "WAIT_RESET" -> {
                        assertThat(Instant.parse(action.get("at").asText())).isEqualTo(periodEnd);
                        waitReset = true;
                    }
                    default -> throw new AssertionError("unexpected action " + action);
                }
            }
            assertThat(topUp && upgrade && waitReset).isTrue();

            HttpResponse<String> sseAccept =
                    postJson(port, "/v1/chat/completions", rawToken, payload, Map.of("Accept", "text/event-stream"));
            assertThat(sseAccept.statusCode()).isEqualTo(402);
            assertThat(sseAccept.headers().firstValue("Content-Type").orElse(""))
                    .contains("application/json");
            JsonNode sseError = json(sseAccept.body()).get("error");
            assertThat(sseError.get("code").asText()).isEqualTo("INSUFFICIENT_BALANCE");
            assertThat(sseError.get("actions")).hasSize(3);
        } finally {
            jdbc.update("DELETE FROM subscriptions WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM credit_packs WHERE code = ?", packCode);
            jdbc.update("DELETE FROM plans WHERE code IN (?, ?)", currentPlanCode, otherPlanCode);
        }
    }

    @Test
    void quotaWarnIsSentOnceWhenSubscriptionUsageCrossesEightyPercent() throws Exception {
        setUp((exchange, body) -> StubUpstream.sendJson(exchange, 200, COMPLETION_JSON, Map.of()));
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String planCode = "qkwarn-" + suffix;
        try {
            // One request costs 158 micros in this fixture; 158 / 180 = 87.8% >= 80%.
            PlanRow plan = new PlanRow();
            plan.setCode(planCode);
            plan.setName("预警测试套餐");
            plan.setPriceCents(990L);
            plan.setPeriodDays(30);
            plan.setIncludedMicros(180L);
            plan.setMaxConcurrency(5);
            plan.setRpmLimit(60);
            plan.setTpmLimit(100000);
            plan.setStatus("ACTIVE");
            plan.setCreatedAt(Instant.now());
            planMapper.insert(plan);
            Instant now = Instant.now();
            jdbc.update(
                    "INSERT INTO subscriptions (user_id, plan_id, status, period_start, period_end, auto_renew, "
                            + "created_at, updated_at) VALUES (?, ?, 'ACTIVE', ?, ?, 0, ?, ?)",
                    userId,
                    plan.getId(),
                    java.sql.Timestamp.from(now.minusSeconds(86_400)),
                    java.sql.Timestamp.from(now.plusSeconds(29 * 86_400)),
                    java.sql.Timestamp.from(now),
                    java.sql.Timestamp.from(now));
            String payload = "{\"model\":\"" + model
                    + "\",\"stream\":false,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";
            assertThat(postJson(port, "/v1/chat/completions", rawToken, payload).statusCode())
                    .isEqualTo(200);
            assertThat(postJson(port, "/v1/chat/completions", rawToken, payload).statusCode())
                    .isEqualTo(200);

            assertThat(jdbc.queryForObject(
                            "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = 'QUOTA_WARN'",
                            Integer.class,
                            userId))
                    .isEqualTo(1);
            String body = jdbc.queryForObject(
                    "SELECT body FROM notifications WHERE user_id = ? AND kind = 'QUOTA_WARN'", String.class, userId);
            String title = jdbc.queryForObject(
                    "SELECT title FROM notifications WHERE user_id = ? AND kind = 'QUOTA_WARN'", String.class, userId);
            assertThat(title).isEqualTo("本期套餐额度已用 80%");
            assertThat(body).contains("预警测试套餐").contains("本期额度已使用").contains("重置");
        } finally {
            jdbc.update("DELETE FROM subscriptions WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM plans WHERE code = ?", planCode);
        }
    }

    @Test
    void usageSummaryAggregatesModelClientFailuresBurnEstimateAndModelMultiplier() throws Exception {
        setUp((exchange, body) -> {
            if (new String(body, java.nio.charset.StandardCharsets.UTF_8).contains("fail-me")) {
                StubUpstream.sendJson(exchange, 500, "{\"error\":{\"message\":\"boom\"}}", Map.of());
            } else {
                StubUpstream.sendJson(exchange, 200, COMPLETION_JSON, Map.of());
            }
        });
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String baseModel = "qbase-" + suffix;
        String secondEmail = uniqueEmail("summary-empty");
        long secondUserId = -1;
        try {
            PricingRuleRow baseRule = new PricingRuleRow();
            baseRule.setModel(baseModel);
            baseRule.setInputPriceMicrosPerMillion(1_000L);
            baseRule.setOutputPriceMicrosPerMillion(2_000L);
            baseRule.setEffectiveFrom(Instant.now().minusSeconds(60));
            baseRule.setCreatedAt(Instant.now());
            assertThat(pricingRuleMapper.insert(baseRule)).isEqualTo(1);
            pricingService.evict(baseModel);
            pricingService.evict(model);

            HttpResponse<String> ok = postJson(
                    port,
                    "/v1/chat/completions",
                    rawToken,
                    "{\"model\":\"" + model + "\",\"stream\":false,"
                            + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}",
                    Map.of("X-BF-Client-Feature", "memory-extract"));
            assertThat(ok.statusCode()).isEqualTo(200);
            HttpResponse<String> failed = postJson(
                    port,
                    "/v1/chat/completions",
                    rawToken,
                    "{\"model\":\"" + model + "\",\"stream\":false,"
                            + "\"messages\":[{\"role\":\"user\",\"content\":\"fail-me\"}]}",
                    Map.of("X-BF-Client-Feature", "memory-extract"));
            assertThat(failed.statusCode()).isEqualTo(502);
            // Synthetic truncated-stream failure that was charged by estimate (16 micros).
            String syntheticRequest =
                    "bfreq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
            java.sql.Timestamp now = java.sql.Timestamp.from(Instant.now());
            jdbc.update(
                    "INSERT INTO chat_requests (request_id, user_id, token_id, client_feature, model, stream, "
                            + "status, settle_status, usage_source, prompt_tokens, completion_tokens, hold_micros, "
                            + "cost_micros, created_at, finished_at) VALUES (?, ?, ?, 'chat', ?, 0, 'UPSTREAM_FAILED', "
                            + "'SETTLED', 'ESTIMATED', 10, 2, 100, 16, ?, ?)",
                    syntheticRequest,
                    userId,
                    tokenId,
                    model,
                    now,
                    now);

            HttpResponse<String> response = get(port, "/api/usage/summary", accessToken, null);
            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode summary = json(response.body());
            assertThat(summary.get("subscription").get("active").asBoolean()).isFalse();
            assertThat(summary.get("subscription").get("status").asText()).isEqualTo("NONE");
            assertThat(summary.get("wallet").get("totalAvailableMicros").asLong())
                    .isEqualTo(INITIAL_GRANT - 158L);

            JsonNode modelUsage = null;
            for (JsonNode item : summary.get("byModel")) {
                if (item.get("model").asText().equals(model)) {
                    modelUsage = item;
                }
            }
            assertThat(modelUsage).isNotNull();
            assertThat(modelUsage.get("requests").asLong()).isEqualTo(3L);
            assertThat(modelUsage.get("failedRequests").asLong()).isEqualTo(2L);
            assertThat(modelUsage.get("costMicros").asLong()).isEqualTo(174L);
            assertThat(modelUsage.get("multiplier").asDouble()).isEqualTo(2000.0);

            JsonNode clientExtract = null;
            JsonNode clientChat = null;
            for (JsonNode item : summary.get("byClient")) {
                if (item.get("clientFeature").asText().equals("memory-extract")) {
                    clientExtract = item;
                } else if (item.get("clientFeature").asText().equals("chat")) {
                    clientChat = item;
                }
            }
            assertThat(clientExtract).isNotNull();
            assertThat(clientExtract.get("requests").asLong()).isEqualTo(2L);
            assertThat(clientExtract.get("failedRequests").asLong()).isEqualTo(1L);
            assertThat(clientExtract.get("costMicros").asLong()).isEqualTo(158L);
            assertThat(clientChat).isNotNull();
            assertThat(clientChat.get("requests").asLong()).isEqualTo(1L);
            assertThat(clientChat.get("failedRequests").asLong()).isEqualTo(1L);
            assertThat(clientChat.get("costMicros").asLong()).isEqualTo(16L);

            JsonNode failedUsage = summary.get("failedRequests");
            assertThat(failedUsage.get("failed").asLong()).isEqualTo(2L);
            assertThat(failedUsage.get("charged").asLong()).isEqualTo(1L);
            assertThat(failedUsage.get("released").asLong()).isEqualTo(1L);
            assertThat(failedUsage.get("chargedMicros").asLong()).isEqualTo(16L);
            assertThat(summary.get("recentDailyBurnMicros").asLong()).isEqualTo(24L);
            assertThat(summary.get("estimatedDaysRemaining").asLong()).isEqualTo(4_166_660L);

            JsonNode models = json(get(port, "/v1/models", rawToken, null).body());
            JsonNode listed = null;
            for (JsonNode item : models.get("data")) {
                if (item.get("id").asText().equals(model)) {
                    listed = item;
                }
            }
            assertThat(listed).isNotNull();
            assertThat(listed.get("x_bf_multiplier").asDouble()).isEqualTo(2000.0);

            HttpResponse<String> reg = postJson(
                    port,
                    "/api/auth/register",
                    null,
                    "{\"email\":\"" + secondEmail + "\",\"password\":\"Reader#Passw0rd\"}");
            assertThat(reg.statusCode()).isEqualTo(201);
            secondUserId = json(reg.body()).get("user").get("id").asLong();
            String secondToken = json(reg.body()).get("accessToken").asText();
            JsonNode emptySummary =
                    json(get(port, "/api/usage/summary", secondToken, null).body());
            assertThat(emptySummary.get("estimatedDaysRemaining").isNull()).isTrue();
            assertThat(emptySummary.get("byModel").size()).isZero();
            assertThat(emptySummary.get("wallet").get("totalAvailableMicros").asLong())
                    .isZero();

            HttpResponse<String> halfRange =
                    get(port, "/api/usage/summary?from=" + Instant.now().minusSeconds(3600), accessToken, null);
            assertThat(halfRange.statusCode()).isEqualTo(400);
            assertThat(json(halfRange.body()).get("error").get("code").asText()).isEqualTo("INVALID_REQUEST");
            HttpResponse<String> badOrder = get(
                    port,
                    "/api/usage/summary?from=" + Instant.now() + "&to="
                            + Instant.now().minusSeconds(10),
                    accessToken,
                    null);
            assertThat(badOrder.statusCode()).isEqualTo(400);
            assertThat(json(badOrder.body()).get("error").get("code").asText()).isEqualTo("INVALID_REQUEST");
        } finally {
            jdbc.update("DELETE FROM pricing_rules WHERE model = ?", baseModel);
            pricingService.evict(baseModel);
            pricingService.evict(model);
            if (secondUserId > 0) {
                DbCleanup.deleteUser(jdbc, secondUserId);
            }
        }
    }

    private PlanRow insertPlan(String code, String name) {
        PlanRow plan = new PlanRow();
        plan.setCode(code);
        plan.setName(name);
        plan.setPriceCents(1990L);
        plan.setPeriodDays(30);
        plan.setIncludedMicros(3_000_000L);
        plan.setMaxConcurrency(5);
        plan.setRpmLimit(60);
        plan.setTpmLimit(100000);
        plan.setStatus("ACTIVE");
        plan.setCreatedAt(Instant.now());
        planMapper.insert(plan);
        return plan;
    }

    private void setUp(StubUpstream.Handler handler) throws Exception {
        stub = new StubUpstream(handler);
        model = "it-model-" + UUID.randomUUID().toString().substring(0, 8);
        String modelsJson = "[{\"id\":\"" + model
                + "\",\"display_name\":\"IT Model\",\"context_window\":8192,\"max_output_tokens\":1024}]";
        Keyring.EncryptedSecret secret = keyring.encrypt(UPSTREAM_KEY);
        UpstreamChannelRow channel = new UpstreamChannelRow();
        channel.setProvider("stub");
        channel.setBaseUrl(stub.baseUrl());
        channel.setApiKeyCiphertext(secret.ciphertext());
        channel.setApiKeyKid(secret.kid());
        channel.setModelsJson(modelsJson);
        channel.setWeight(100);
        channel.setMaxConcurrency(50);
        channel.setStatus("ACTIVE");
        channel.setCreatedAt(Instant.now());
        assertThat(channelMapper.insert(channel)).isEqualTo(1);
        channelId = channel.getId();

        String email = uniqueEmail("chat");
        HttpResponse<String> registered = postJson(
                port,
                "/api/auth/register",
                null,
                "{\"email\":\"" + email + "\",\"password\":\"" + USER_PASSWORD + "\"}");
        assertThat(registered.statusCode()).isEqualTo(201);
        userId = json(registered.body()).get("user").get("id").asLong();
        accessToken = json(registered.body()).get("accessToken").asText();

        HttpResponse<String> tokenResponse =
                postJson(port, "/api/service-tokens", accessToken, "{\"name\":\"it-token\"}");
        assertThat(tokenResponse.statusCode()).isEqualTo(201);
        rawToken = json(tokenResponse.body()).get("token").asText();
        tokenId = json(tokenResponse.body()).get("id").asLong();

        PricingRuleRow rule = new PricingRuleRow();
        rule.setModel(model);
        rule.setInputPriceMicrosPerMillion(INPUT_PRICE);
        rule.setOutputPriceMicrosPerMillion(OUTPUT_PRICE);
        rule.setEffectiveFrom(Instant.now().minusSeconds(60));
        rule.setCreatedAt(Instant.now());
        assertThat(pricingRuleMapper.insert(rule)).isEqualTo(1);
        transactionTemplate.executeWithoutResult(status ->
                walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(INITIAL_GRANT), "TEST_SEED", "it"));
    }

    private Map<String, Object> chatRequest(String requestId) {
        return jdbc.queryForMap("SELECT * FROM chat_requests WHERE request_id = ?", requestId);
    }

    private Map<String, Object> latestChatRequest() {
        return jdbc.queryForMap("SELECT * FROM chat_requests WHERE user_id = ? ORDER BY id DESC LIMIT 1", userId);
    }
}
