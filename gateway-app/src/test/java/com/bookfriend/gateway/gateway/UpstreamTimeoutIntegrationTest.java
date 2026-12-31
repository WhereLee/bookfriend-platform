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

/** Short first-byte timeout profile: slow upstream maps to 504 UPSTREAM_TIMEOUT after the retry budget. */
@Tag("integration")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"bf.gateway.upstream.first-byte-timeout-ms=300", "bf.gateway.upstream.retry-max-attempts=1"})
@ActiveProfiles("test")
@AutoConfigureObservability
class UpstreamTimeoutIntegrationTest {

    private static final String USER_PASSWORD = "Reader#Passw0rd";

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
    TransactionTemplate transactionTemplate;

    private StubUpstream stub;
    private long channelId;
    private long userId;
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
    void slowFirstByteMapsToGatewayTimeout() throws Exception {
        stub = new StubUpstream((exchange, body) -> {
            StubUpstream.sleep(1500);
            StubUpstream.sendJson(exchange, 200, "{}", Map.of());
        });
        model = "it-slow-" + UUID.randomUUID().toString().substring(0, 8);
        String modelsJson = "[{\"id\":\"" + model + "\",\"context_window\":4096,\"max_output_tokens\":512}]";
        Keyring.EncryptedSecret secret = keyring.encrypt("slow-key");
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

        String email = uniqueEmail("slow");
        HttpResponse<String> registered = postJson(
                port,
                "/api/auth/register",
                null,
                "{\"email\":\"" + email + "\",\"password\":\"" + USER_PASSWORD + "\"}");
        assertThat(registered.statusCode()).isEqualTo(201);
        userId = json(registered.body()).get("user").get("id").asLong();
        String accessToken = json(registered.body()).get("accessToken").asText();
        HttpResponse<String> tokenResponse =
                postJson(port, "/api/service-tokens", accessToken, "{\"name\":\"slow-token\"}");
        String rawToken = json(tokenResponse.body()).get("token").asText();

        PricingRuleRow rule = new PricingRuleRow();
        rule.setModel(model);
        rule.setInputPriceMicrosPerMillion(2_000_000L);
        rule.setOutputPriceMicrosPerMillion(8_000_000L);
        rule.setEffectiveFrom(Instant.now().minusSeconds(60));
        rule.setCreatedAt(Instant.now());
        pricingRuleMapper.insert(rule);
        transactionTemplate.executeWithoutResult(status ->
                walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(100_000_000L), "TEST_SEED", "it"));

        HttpResponse<String> response = postJson(
                port,
                "/v1/chat/completions",
                rawToken,
                "{\"model\":\"" + model + "\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");

        assertThat(response.statusCode()).isEqualTo(504);
        var error = json(response.body()).get("error");
        assertThat(error.get("code").asText()).isEqualTo("UPSTREAM_TIMEOUT");
        assertThat(error.get("type").asText()).isEqualTo("api_error");
        assertThat(stub.requests()).hasSize(2);

        Map<String, Object> row =
                jdbc.queryForMap("SELECT * FROM chat_requests WHERE user_id = ? ORDER BY id DESC LIMIT 1", userId);
        assertThat(row.get("status")).isEqualTo("UPSTREAM_FAILED");
        assertThat(row.get("error_code")).isEqualTo("UPSTREAM_TIMEOUT");
        assertThat(row.get("upstream_http_status")).isNull();
        assertThat(row.get("settle_status")).isEqualTo("RELEASED");
        assertThat(((Number) row.get("cost_micros")).longValue()).isZero();
        Map<String, Object> wallet = jdbc.queryForMap("SELECT * FROM wallets WHERE user_id = ?", userId);
        assertThat(((Number) wallet.get("sub_balance_micros")).longValue()).isEqualTo(100_000_000L);
        assertThat(((Number) wallet.get("sub_held_micros")).longValue()).isZero();
    }
}
