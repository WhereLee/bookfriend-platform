package com.bookfriend.gateway.gateway;

import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.common.crypto.Keyring;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.gateway.upstream.mapper.UpstreamChannelMapper;
import com.bookfriend.gateway.gateway.upstream.model.UpstreamChannelRow;
import com.bookfriend.gateway.metering.mapper.PricingRuleMapper;
import com.bookfriend.gateway.metering.model.PricingRuleRow;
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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

/** End-to-end billing tests (INV-01/02/04/06/07): real HTTP gateway + stub upstream + MySQL + Redis. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class ChatBillingIntegrationTest {

    private static final String USER_PASSWORD = "Reader#Passw0rd";
    private static final long INITIAL_GRANT = 100_000_000L;

    private static final String SSE_ROLE =
            "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1735600000,\"model\":\"m\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"},"
                    + "\"finish_reason\":null}]}\n\n";
    private static final String SSE_CONTENT_ZH =
            "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1735600000,\"model\":\"m\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"你好\"},\"finish_reason\":null}]}\n\n";
    private static final String SSE_CONTENT_EN =
            "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1735600000,\"model\":\"m\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"world\"},\"finish_reason\":null}]}\n\n";
    private static final String SSE_FINISH =
            "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1735600000,\"model\":\"m\","
                    + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n";
    private static final String SSE_DONE = "data: [DONE]\n\n";

    private static final String COMPLETION_100_50 =
            "{\"id\":\"c2\",\"object\":\"chat.completion\",\"created\":1735600000,\"model\":\"m\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                    + "\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":50,\"total_tokens\":150}}";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    Keyring keyring;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    UpstreamChannelMapper channelMapper;

    @Autowired
    PricingRuleMapper pricingRuleMapper;

    @Autowired
    WalletService walletService;

    @Autowired
    TransactionTemplate transactionTemplate;

    @Autowired
    StringRedisTemplate redis;

    private StubUpstream stub;
    private long channelId;
    private long userId;
    private String rawToken;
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
    void upstreamUsageSettlesWithPriceSnapshotAndBalancedLedger() throws Exception {
        setUp(
                (exchange, body) -> StubUpstream.sendJson(exchange, 200, COMPLETION_100_50, Map.of()),
                2_000_000L,
                8_000_000L,
                INITIAL_GRANT);
        String payload = "{\"model\":\"" + model
                + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":256}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(COMPLETION_100_50);
        String requestId =
                response.headers().firstValue("X-BookFriend-Request-Id").orElse("");
        Map<String, Object> row = chatRequest(requestId);
        assertThat(row.get("status")).isEqualTo("COMPLETED");
        assertThat(row.get("settle_status")).isEqualTo("SETTLED");
        assertThat(row.get("usage_source")).isEqualTo("UPSTREAM");
        assertThat(((Number) row.get("prompt_tokens")).intValue()).isEqualTo(100);
        assertThat(((Number) row.get("completion_tokens")).intValue()).isEqualTo(50);
        // cost = ceil((100*2_000_000 + 50*8_000_000) / 1_000_000) = 600
        assertThat(((Number) row.get("cost_micros")).longValue()).isEqualTo(600L);
        // hold = ceil((8*2_000_000 + 256*8_000_000) / 1_000_000) = 2064
        assertThat(((Number) row.get("hold_micros")).longValue()).isEqualTo(2064L);
        assertThat(((Number) row.get("input_unit_price")).longValue()).isEqualTo(2_000_000L);
        assertThat(((Number) row.get("output_unit_price")).longValue()).isEqualTo(8_000_000L);
        assertThat(row.get("price_rule_id")).isNotNull();
        assertThat(row.get("estimator_version")).isEqualTo("v1");

        Map<String, Object> wallet = jdbc.queryForMap("SELECT * FROM wallets WHERE user_id = ?", userId);
        assertThat(((Number) wallet.get("sub_balance_micros")).longValue()).isEqualTo(INITIAL_GRANT - 600L);
        assertThat(((Number) wallet.get("sub_held_micros")).longValue()).isZero();
        Map<String, Object> hold = jdbc.queryForMap("SELECT * FROM holds WHERE request_id = ?", requestId);
        assertThat(hold.get("status")).isEqualTo("SETTLED");
        assertThat(((Number) hold.get("sub_hold_micros")).longValue()).isEqualTo(2064L);
        assertLedgerInvariants(-600L, 1);
    }

    @Test
    void missingUpstreamUsageIsEstimatedByVersionedRule() throws Exception {
        String frames = SSE_ROLE + SSE_CONTENT_ZH + SSE_CONTENT_EN + SSE_FINISH + SSE_DONE;
        setUp(
                (exchange, body) -> {
                    StubUpstream.startSse(exchange);
                    try (OutputStream out = exchange.getResponseBody()) {
                        StubUpstream.writeSse(out, frames);
                    }
                },
                2_000_000L,
                8_000_000L,
                INITIAL_GRANT);
        String payload = "{\"model\":\"" + model + "\",\"stream\":true,"
                + "\"stream_options\":{\"include_usage\":true},"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":64}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(frames);
        String requestId =
                response.headers().firstValue("X-BookFriend-Request-Id").orElse("");
        Map<String, Object> row = chatRequest(requestId);
        assertThat(row.get("status")).isEqualTo("COMPLETED");
        assertThat(row.get("settle_status")).isEqualTo("SETTLED");
        assertThat(row.get("usage_source")).isEqualTo("ESTIMATED");
        // prompt: messages JSON "[{\"role\":\"user\",\"content\":\"hi\"}]" = 32 ASCII chars -> 8 tokens
        assertThat(((Number) row.get("prompt_tokens")).intValue()).isEqualTo(8);
        // completion: "你好" (2 non-ASCII) + "world" (5 ASCII -> ceil(5/4)=2) = 4 tokens
        assertThat(((Number) row.get("completion_tokens")).intValue()).isEqualTo(4);
        // cost = ceil((8*2_000_000 + 4*8_000_000) / 1_000_000) = 48
        assertThat(((Number) row.get("cost_micros")).longValue()).isEqualTo(48L);
        assertThat(((Number) row.get("hold_micros")).longValue()).isEqualTo(528L);
        assertThat(row.get("estimator_version")).isEqualTo("v1");
        Map<String, Object> wallet = jdbc.queryForMap("SELECT * FROM wallets WHERE user_id = ?", userId);
        assertThat(((Number) wallet.get("sub_balance_micros")).longValue()).isEqualTo(INITIAL_GRANT - 48L);
        assertLedgerInvariants(-48L, 1);
    }

    @Test
    void insufficientBalanceReturns402WithoutHoldOrRequestRow() throws Exception {
        setUp(
                (exchange, body) -> StubUpstream.sendJson(exchange, 200, COMPLETION_100_50, Map.of()),
                2_000_000L,
                8_000_000L,
                0L);
        String payload = "{\"model\":\"" + model
                + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":256}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(402);
        JsonNode error = json(response.body()).get("error");
        assertThat(error.get("code").asText()).isEqualTo("INSUFFICIENT_BALANCE");
        assertThat(error.get("type").asText()).isEqualTo("insufficient_quota");
        assertThat(stub.requests()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_requests WHERE user_id = ?", Integer.class, userId))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM holds WHERE user_id = ?", Integer.class, userId))
                .isZero();
        String inflight = redis.opsForValue().get("bf:gw:rl:{" + userId + "}:inflight");
        assertThat(inflight == null || "0".equals(inflight)).isTrue();
    }

    @Test
    void upstreamFailureReleasesHoldWithoutCharge() throws Exception {
        setUp(
                (exchange, body) ->
                        StubUpstream.sendJson(exchange, 500, "{\"error\":{\"message\":\"boom\"}}", Map.of()),
                2_000_000L,
                8_000_000L,
                INITIAL_GRANT);
        String payload = "{\"model\":\"" + model
                + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":256}";

        HttpResponse<String> response = postJson(port, "/v1/chat/completions", rawToken, payload);

        assertThat(response.statusCode()).isEqualTo(502);
        Map<String, Object> row =
                jdbc.queryForMap("SELECT * FROM chat_requests WHERE user_id = ? ORDER BY id DESC LIMIT 1", userId);
        assertThat(row.get("status")).isEqualTo("UPSTREAM_FAILED");
        assertThat(row.get("error_code")).isEqualTo("UPSTREAM_ERROR");
        assertThat(row.get("settle_status")).isEqualTo("RELEASED");
        assertThat(((Number) row.get("cost_micros")).longValue()).isZero();
        assertThat(((Number) row.get("hold_micros")).longValue()).isEqualTo(2064L);
        Map<String, Object> hold = jdbc.queryForMap("SELECT * FROM holds WHERE request_id = ?", row.get("request_id"));
        assertThat(hold.get("status")).isEqualTo("RELEASED");
        Map<String, Object> wallet = jdbc.queryForMap("SELECT * FROM wallets WHERE user_id = ?", userId);
        assertThat(((Number) wallet.get("sub_balance_micros")).longValue()).isEqualTo(INITIAL_GRANT);
        assertThat(((Number) wallet.get("sub_held_micros")).longValue()).isZero();
        Integer consumptionRows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries e JOIN ledger_accounts a ON e.account_id = a.id "
                        + "WHERE a.user_id = ? AND e.entry_type = 'CONSUMPTION'",
                Integer.class,
                userId);
        assertThat(consumptionRows).isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ledger_entries e JOIN ledger_accounts a ON e.account_id = a.id "
                                + "WHERE a.user_id = ?",
                        Integer.class,
                        userId))
                .isEqualTo(1);
    }

    @Test
    void priceVersionChangeNeverAltersEarlierRequests() throws Exception {
        setUp(
                (exchange, body) -> StubUpstream.sendJson(exchange, 200, COMPLETION_100_50, Map.of()),
                2_000_000L,
                8_000_000L,
                INITIAL_GRANT);
        String payload = "{\"model\":\"" + model
                + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":256}";
        HttpResponse<String> first = postJson(port, "/v1/chat/completions", rawToken, payload);
        assertThat(first.statusCode()).isEqualTo(200);
        String firstId = first.headers().firstValue("X-BookFriend-Request-Id").orElse("");
        Map<String, Object> firstRow = chatRequest(firstId);
        long ruleA = ((Number) firstRow.get("price_rule_id")).longValue();
        assertThat(((Number) firstRow.get("cost_micros")).longValue()).isEqualTo(600L);

        PricingRuleRow ruleB = new PricingRuleRow();
        ruleB.setModel(model);
        ruleB.setInputPriceMicrosPerMillion(10_000_000L);
        ruleB.setOutputPriceMicrosPerMillion(40_000_000L);
        ruleB.setEffectiveFrom(Instant.now().minusSeconds(1));
        ruleB.setCreatedAt(Instant.now());
        pricingRuleMapper.insert(ruleB);

        HttpResponse<String> second = postJson(port, "/v1/chat/completions", rawToken, payload);
        assertThat(second.statusCode()).isEqualTo(200);
        String secondId = second.headers().firstValue("X-BookFriend-Request-Id").orElse("");
        Map<String, Object> secondRow = chatRequest(secondId);
        assertThat(((Number) secondRow.get("price_rule_id")).longValue()).isEqualTo(ruleB.getId());
        assertThat(((Number) secondRow.get("input_unit_price")).longValue()).isEqualTo(10_000_000L);
        assertThat(((Number) secondRow.get("output_unit_price")).longValue()).isEqualTo(40_000_000L);
        // cost = ceil((100*10_000_000 + 50*40_000_000) / 1_000_000) = 3000
        assertThat(((Number) secondRow.get("cost_micros")).longValue()).isEqualTo(3000L);

        Map<String, Object> firstAgain = chatRequest(firstId);
        assertThat(((Number) firstAgain.get("price_rule_id")).longValue()).isEqualTo(ruleA);
        assertThat(((Number) firstAgain.get("input_unit_price")).longValue()).isEqualTo(2_000_000L);
        assertThat(((Number) firstAgain.get("output_unit_price")).longValue()).isEqualTo(8_000_000L);
        assertThat(((Number) firstAgain.get("cost_micros")).longValue()).isEqualTo(600L);
        Map<String, Object> wallet = jdbc.queryForMap("SELECT * FROM wallets WHERE user_id = ?", userId);
        assertThat(((Number) wallet.get("sub_balance_micros")).longValue()).isEqualTo(INITIAL_GRANT - 3600L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pricing_rules WHERE model = ?", Integer.class, model))
                .isEqualTo(2);
        Long groupSum = jdbc.queryForObject(
                "SELECT SUM(amount_micros) FROM ledger_entries WHERE request_id = ? GROUP BY entry_group",
                Long.class,
                secondId);
        assertThat(groupSum).isZero();
    }

    private void setUp(StubUpstream.Handler handler, long inputPrice, long outputPrice, long grant) throws Exception {
        stub = new StubUpstream(handler);
        model = "bill-model-" + UUID.randomUUID().toString().substring(0, 8);
        String modelsJson = "[{\"id\":\"" + model
                + "\",\"display_name\":\"Billing Model\",\"context_window\":8192,\"max_output_tokens\":1024}]";
        Keyring.EncryptedSecret secret = keyring.encrypt("billing-stub-key");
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
        channelMapper.insert(channel);
        channelId = channel.getId();

        String email = uniqueEmail("billing");
        HttpResponse<String> registered = postJson(
                port,
                "/api/auth/register",
                null,
                "{\"email\":\"" + email + "\",\"password\":\"" + USER_PASSWORD + "\"}");
        assertThat(registered.statusCode()).isEqualTo(201);
        userId = json(registered.body()).get("user").get("id").asLong();
        String accessToken = json(registered.body()).get("accessToken").asText();
        HttpResponse<String> tokenResponse =
                postJson(port, "/api/service-tokens", accessToken, "{\"name\":\"billing-token\"}");
        rawToken = json(tokenResponse.body()).get("token").asText();

        PricingRuleRow rule = new PricingRuleRow();
        rule.setModel(model);
        rule.setInputPriceMicrosPerMillion(inputPrice);
        rule.setOutputPriceMicrosPerMillion(outputPrice);
        rule.setEffectiveFrom(Instant.now().minusSeconds(120));
        rule.setCreatedAt(Instant.now());
        pricingRuleMapper.insert(rule);
        if (grant > 0) {
            transactionTemplate.executeWithoutResult(status ->
                    walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(grant), "TEST_SEED", "it"));
        }
    }

    private Map<String, Object> chatRequest(String requestId) {
        return jdbc.queryForMap("SELECT * FROM chat_requests WHERE request_id = ?", requestId);
    }

    private void assertLedgerInvariants(long expectedUserDelta, int expectedConsumptionEntries) {
        Long groupSum = jdbc.queryForObject(
                "SELECT SUM(amount_micros) FROM ledger_entries WHERE entry_type = 'CONSUMPTION' AND entry_group IN ("
                        + "SELECT e.entry_group FROM ledger_entries e JOIN ledger_accounts a ON e.account_id = a.id "
                        + "WHERE a.user_id = ?) GROUP BY entry_group",
                Long.class,
                userId);
        assertThat(groupSum).isZero();
        Integer consumptionRows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries e JOIN ledger_accounts a ON e.account_id = a.id "
                        + "WHERE a.user_id = ? AND e.entry_type = 'CONSUMPTION'",
                Integer.class,
                userId);
        assertThat(consumptionRows).isEqualTo(expectedConsumptionEntries);
        Long userNet = jdbc.queryForObject(
                "SELECT COALESCE(SUM(e.amount_micros), 0) FROM ledger_entries e "
                        + "JOIN ledger_accounts a ON e.account_id = a.id "
                        + "WHERE a.user_id = ? AND a.account_type = 'USER_SUBSCRIPTION'",
                Long.class,
                userId);
        assertThat(userNet).isEqualTo(INITIAL_GRANT + expectedUserDelta);
        Long walletBalance =
                jdbc.queryForObject("SELECT sub_balance_micros FROM wallets WHERE user_id = ?", Long.class, userId);
        assertThat(walletBalance).isEqualTo(userNet);
    }
}
