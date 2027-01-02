package com.bookfriend.gateway.admin;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.metering.model.PriceSnapshot;
import com.bookfriend.gateway.metering.service.PricingService;
import com.bookfriend.gateway.support.DbCleanup;
import com.bookfriend.gateway.wallet.service.WalletService;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

/** M4 ops management: channels, pricing, catalog, wallet adjustment, users, queries, CORS/OpenAPI. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class OpsManagementIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    WalletService walletService;

    @Autowired
    PricingService pricingService;

    @Autowired
    TransactionTemplate transactionTemplate;

    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> channelIds = new ArrayList<>();
    private final List<Long> pricingIds = new ArrayList<>();
    private final List<Long> planIds = new ArrayList<>();
    private final List<Long> packIds = new ArrayList<>();
    private final List<String> orderNos = new ArrayList<>();
    private final List<String> refundNos = new ArrayList<>();
    private final List<String> requestIds = new ArrayList<>();
    private long auditStartId;

    @BeforeEach
    void captureBaseline() {
        auditStartId = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM audit_logs", Long.class);
    }

    @AfterEach
    void cleanUp() {
        for (String requestId : requestIds) {
            jdbc.update("DELETE FROM chat_requests WHERE request_id = ?", requestId);
        }
        for (String orderNo : orderNos) {
            jdbc.update("DELETE FROM refund_orders WHERE order_no = ?", orderNo);
            jdbc.update("DELETE FROM payment_orders WHERE order_no = ?", orderNo);
        }
        for (String refundNo : refundNos) {
            jdbc.update("DELETE FROM refund_orders WHERE refund_no = ?", refundNo);
        }
        for (Long channelId : channelIds) {
            jdbc.update("DELETE FROM upstream_channels WHERE id = ?", channelId);
        }
        for (Long pricingId : pricingIds) {
            jdbc.update("DELETE FROM pricing_rules WHERE id = ?", pricingId);
        }
        for (Long planId : planIds) {
            jdbc.update("DELETE FROM plans WHERE id = ?", planId);
        }
        for (Long packId : packIds) {
            jdbc.update("DELETE FROM credit_packs WHERE id = ?", packId);
        }
        for (Long userId : userIds) {
            DbCleanup.deleteUser(jdbc, userId);
        }
        jdbc.update("DELETE FROM audit_logs WHERE id > ?", auditStartId);
    }

    @Test
    void opsEndpointsRequireOpsJwtAndRejectServiceTokens() throws Exception {
        Session reader = register("ops-role-reader");
        assertThat(get(port, "/api/ops/overview", null, null).statusCode()).isEqualTo(401);
        HttpResponse<String> forbidden = get(port, "/api/ops/overview", reader.token(), null);
        assertThat(forbidden.statusCode()).isEqualTo(403);
        assertThat(json(forbidden.body()).get("error").get("code").asText()).isEqualTo("FORBIDDEN");

        HttpResponse<String> created = postJson(port, "/api/service-tokens", reader.token(), "{\"name\":\"ops-role\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        String serviceToken = json(created.body()).get("token").asText();
        HttpResponse<String> withServiceToken = get(port, "/api/ops/channels", serviceToken, null);
        assertThat(withServiceToken.statusCode()).isEqualTo(401);
        assertThat(json(withServiceToken.body()).get("error").get("code").asText())
                .isEqualTo("TOKEN_INVALID");
        assertThat(serviceToken).startsWith("sk-bf-");

        Session ops = registerOps("ops-role-ops");
        HttpResponse<String> overview = get(port, "/api/ops/overview", ops.token(), null);
        assertThat(overview.statusCode()).isEqualTo(200);
        JsonNode body = json(overview.body());
        assertThat(body.get("openReconByKind").has("USAGE")).isTrue();
        assertThat(body.get("openReconByKind").has("LEDGER")).isTrue();
        assertThat(body.get("openReconByKind").has("PAYMENT")).isTrue();
        assertThat(body.has("channels")).isTrue();
        assertThat(body.has("netRevenueFen")).isTrue();
    }

    @Test
    void channelsAreMaskedValidatedAuditedAndDisabledChannelsLeaveTheCatalog() throws Exception {
        Session reader = register("ch-reader");
        Session ops = registerOps("ch-ops");
        String model = "it-model-" + unique();
        String secret = "sk-it-secret-key-abcd";

        String createBody = "{\"provider\":\"it-provider\",\"baseUrl\":\"http://127.0.0.1:18099/v1/\","
                + "\"apiKey\":\"" + secret + "\",\"models\":[{\"id\":\"" + model
                + "\",\"displayName\":\"IT Model\",\"contextWindow\":8192,\"maxOutputTokens\":1024}],"
                + "\"weight\":50,\"maxConcurrency\":7}";
        HttpResponse<String> created = postJson(port, "/api/ops/channels", ops.token(), createBody);
        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode channel = json(created.body());
        long channelId = channel.get("id").asLong();
        channelIds.add(channelId);

        // OPS-10: keep a second ACTIVE channel so disabling the first is not "the last channel",
        // and the last-channel guard can be asserted at the end of this test.
        String keepModel = "it-model-keep-" + unique();
        HttpResponse<String> keepCreated = postJson(
                port,
                "/api/ops/channels",
                ops.token(),
                "{\"provider\":\"it-provider\",\"baseUrl\":\"http://127.0.0.1:18099/v1/\","
                        + "\"apiKey\":\"sk-it-keep-key-abcd\",\"models\":[{\"id\":\"" + keepModel
                        + "\",\"displayName\":\"Keep\",\"contextWindow\":8192,\"maxOutputTokens\":1024}],"
                        + "\"weight\":10,\"maxConcurrency\":2}");
        assertThat(keepCreated.statusCode()).isEqualTo(201);
        long keepChannelId = json(keepCreated.body()).get("id").asLong();
        channelIds.add(keepChannelId);
        assertThat(channel.get("baseUrl").asText()).isEqualTo("http://127.0.0.1:18099/v1");
        assertThat(channel.get("apiKeyMasked").asText()).isEqualTo("sk-...abcd");
        assertThat(channel.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(channel.get("weight").asInt()).isEqualTo(50);
        assertThat(channel.get("maxConcurrency").asInt()).isEqualTo(7);
        assertThat(channel.get("models").get(0).get("contextWindow").asInt()).isEqualTo(8192);
        assertThat(created.body())
                .doesNotContain(secret)
                .doesNotContain("apiKeyCiphertext")
                .doesNotContain("\"apiKey\"");

        byte[] ciphertext = jdbc.queryForObject(
                "SELECT api_key_ciphertext FROM upstream_channels WHERE id = ?", byte[].class, channelId);
        assertThat(ciphertext).isNotNull();
        assertThat(new String(ciphertext, StandardCharsets.ISO_8859_1)).doesNotContain(secret);
        assertThat(jdbc.queryForObject(
                        "SELECT api_key_last4 FROM upstream_channels WHERE id = ?", String.class, channelId))
                .isEqualTo("abcd");

        // Validation: host allowlist (SSRF guard), scheme, empty models, missing key.
        assertThat(postJson(
                                port,
                                "/api/ops/channels",
                                ops.token(),
                                "{\"provider\":\"bad\",\"baseUrl\":\"http://evil.example.com/v1\",\"apiKey\":\"sk-x\","
                                        + "\"models\":[{\"id\":\"m\",\"contextWindow\":1,\"maxOutputTokens\":1}]}")
                        .statusCode())
                .isEqualTo(400);
        assertThat(postJson(
                                port,
                                "/api/ops/channels",
                                ops.token(),
                                "{\"provider\":\"bad\",\"baseUrl\":\"ftp://127.0.0.1/v1\",\"apiKey\":\"sk-x\","
                                        + "\"models\":[{\"id\":\"m\",\"contextWindow\":1,\"maxOutputTokens\":1}]}")
                        .statusCode())
                .isEqualTo(400);
        assertThat(postJson(
                                port,
                                "/api/ops/channels",
                                ops.token(),
                                "{\"provider\":\"bad\",\"baseUrl\":\"http://127.0.0.1:18099/v1\",\"apiKey\":\"sk-x\","
                                        + "\"models\":[]}")
                        .statusCode())
                .isEqualTo(400);

        // Audit captures the create with credentials masked.
        Map<String, Object> audit = jdbc.queryForMap(
                "SELECT CAST(before_json AS CHAR) AS before_json, CAST(after_json AS CHAR) AS after_json, actor_id "
                        + "FROM audit_logs WHERE action = 'CHANNEL_CREATE' AND target_id = ?",
                Long.toString(channelId));
        assertThat(String.valueOf(audit.get("before_json"))).contains("***").doesNotContain(secret);
        assertThat(String.valueOf(audit.get("after_json"))).contains("SUCCESS");
        assertThat(String.valueOf(audit.get("actor_id"))).isEqualTo(Long.toString(ops.userId()));

        // Model visible in /v1/models, then disabled channel hides it immediately.
        assertThat(get(port, "/v1/models", reader.token(), null).body()).contains(model);
        HttpResponse<String> disabled =
                patch(port, "/api/ops/channels/" + channelId, ops.token(), "{\"status\":\"DISABLED\"}");
        assertThat(disabled.statusCode()).isEqualTo(200);
        assertThat(json(disabled.body()).get("status").asText()).isEqualTo("DISABLED");
        assertThat(get(port, "/v1/models", reader.token(), null).body()).doesNotContain(model);

        // Rotate key + re-enable: last4 changes, ciphertext changes, old/new plaintext never returned/audited.
        String newSecret = "sk-rotated-secret-wxyz";
        HttpResponse<String> rotated = patch(
                port,
                "/api/ops/channels/" + channelId,
                ops.token(),
                "{\"apiKey\":\"" + newSecret + "\",\"status\":\"ACTIVE\",\"weight\":9}");
        assertThat(rotated.statusCode()).isEqualTo(200);
        assertThat(json(rotated.body()).get("apiKeyMasked").asText()).isEqualTo("sk-...wxyz");
        assertThat(json(rotated.body()).get("weight").asInt()).isEqualTo(9);
        assertThat(rotated.body()).doesNotContain(newSecret);
        byte[] rotatedCiphertext = jdbc.queryForObject(
                "SELECT api_key_ciphertext FROM upstream_channels WHERE id = ?", byte[].class, channelId);
        assertThat(rotatedCiphertext).isNotEqualTo(ciphertext);
        assertThat(get(port, "/v1/models", reader.token(), null).body()).contains(model);
        List<String> updateAudits = jdbc.queryForList(
                "SELECT CAST(before_json AS CHAR) FROM audit_logs WHERE action = 'CHANNEL_UPDATE' AND target_id = ?",
                String.class,
                Long.toString(channelId));
        assertThat(updateAudits).hasSize(2);
        assertThat(updateAudits).allSatisfy(json -> assertThat(json).contains("***"));
        assertThat(updateAudits).noneMatch(json -> json.contains(newSecret) || json.contains(secret));

        assertThat(patch(port, "/api/ops/channels/" + channelId, ops.token(), "{}")
                        .statusCode())
                .isEqualTo(400);
        assertThat(patch(port, "/api/ops/channels/99999999", ops.token(), "{\"status\":\"DISABLED\"}")
                        .statusCode())
                .isEqualTo(404);
        assertThat(get(port, "/api/ops/channels", ops.token(), null).body())
                .doesNotContain(secret)
                .doesNotContain(newSecret);

        // OPS-10: disabling the last remaining ACTIVE channel is refused.
        assertThat(patch(port, "/api/ops/channels/" + channelId, ops.token(), "{\"status\":\"DISABLED\"}")
                        .statusCode())
                .isEqualTo(200);
        Integer otherActive = jdbc.queryForObject(
                "SELECT COUNT(*) FROM upstream_channels WHERE status = 'ACTIVE' AND id NOT IN (?, ?)",
                Integer.class,
                channelId,
                keepChannelId);
        HttpResponse<String> last =
                patch(port, "/api/ops/channels/" + keepChannelId, ops.token(), "{\"status\":\"DISABLED\"}");
        assertThat(last.statusCode()).isEqualTo(otherActive != null && otherActive == 0 ? 409 : 200);
    }

    @Test
    void pricingRulesAreAppendOnlyValidatedAndEvictTheEffectivePriceCache() throws Exception {
        Session ops = registerOps("price-ops");
        String model = "it-price-" + unique();
        String first = "{\"model\":\"" + model + "\",\"inputPriceMicrosPerMillion\":1000000,"
                + "\"outputPriceMicrosPerMillion\":2000000,\"effectiveFrom\":\"2026-01-01T00:00:00Z\"}";
        String second = "{\"model\":\"" + model + "\",\"inputPriceMicrosPerMillion\":3000000,"
                + "\"outputPriceMicrosPerMillion\":4000000,\"effectiveFrom\":\"2026-06-01T00:00:00Z\"}";
        HttpResponse<String> created1 = postJson(port, "/api/ops/pricing-rules", ops.token(), first);
        assertThat(created1.statusCode()).isEqualTo(201);
        pricingIds.add(json(created1.body()).get("id").asLong());
        HttpResponse<String> created2 = postJson(port, "/api/ops/pricing-rules", ops.token(), second);
        assertThat(created2.statusCode()).isEqualTo(201);
        long secondId = json(created2.body()).get("id").asLong();
        pricingIds.add(secondId);

        JsonNode rules = json(get(port, "/api/ops/pricing-rules?model=" + model, ops.token(), null)
                .body());
        assertThat(rules.size()).isEqualTo(2);
        assertThat(rules.get(0).get("id").asLong()).isEqualTo(secondId);
        assertThat(rules.get(0).get("inputPriceMicrosPerMillion").asLong()).isEqualTo(3_000_000L);
        assertThat(rules.get(1).get("inputPriceMicrosPerMillion").asLong()).isEqualTo(1_000_000L);

        HttpResponse<String> duplicate = postJson(port, "/api/ops/pricing-rules", ops.token(), second);
        assertThat(duplicate.statusCode()).isEqualTo(409);
        assertThat(json(duplicate.body()).get("error").get("code").asText()).isEqualTo("CONFLICT");
        assertThat(postJson(
                                port,
                                "/api/ops/pricing-rules",
                                ops.token(),
                                "{\"model\":\"" + model + "\",\"inputPriceMicrosPerMillion\":-1,"
                                        + "\"outputPriceMicrosPerMillion\":1}")
                        .statusCode())
                .isEqualTo(400);
        assertThat(postJson(
                                port,
                                "/api/ops/pricing-rules",
                                ops.token(),
                                "{\"model\":\"" + model + "\",\"inputPriceMicrosPerMillion\":1000000000001,"
                                        + "\"outputPriceMicrosPerMillion\":1}")
                        .statusCode())
                .isEqualTo(400);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'PRICING_RULE_CREATE' AND actor_id = ? "
                                + "AND CAST(after_json AS CHAR) LIKE '%SUCCESS%'",
                        Integer.class, Long.toString(ops.userId())))
                .isEqualTo(2);

        // Effective price resolution sees the newest version; appending a later version takes effect.
        PriceSnapshot before = pricingService.resolveEffective(model);
        assertThat(before.priceRuleId()).isEqualTo(secondId);
        Instant future = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MILLIS);
        String third = "{\"model\":\"" + model + "\",\"inputPriceMicrosPerMillion\":5000000,"
                + "\"outputPriceMicrosPerMillion\":6000000,\"effectiveFrom\":\"" + future + "\"}";
        HttpResponse<String> created3 = postJson(port, "/api/ops/pricing-rules", ops.token(), third);
        assertThat(created3.statusCode()).isEqualTo(201);
        pricingIds.add(json(created3.body()).get("id").asLong());
        // effective_from in the future must not hijack today's price.
        assertThat(pricingService.resolveEffective(model).priceRuleId()).isEqualTo(secondId);
    }

    @Test
    void catalogPlansAndPacksOpsCrudReflectInReaderProducts() throws Exception {
        Session reader = register("catalog-reader");
        Session ops = registerOps("catalog-ops");
        String planCode = "it-plan-" + unique();
        String packCode = "it-pack-" + unique();
        String modelA = "catalog-model-" + unique();
        String planBody = "{\"code\":\"" + planCode + "\",\"name\":\"集成测试套餐\",\"priceCents\":1234,"
                + "\"periodDays\":30,\"includedMicros\":5000000,\"maxConcurrency\":3,\"rpmLimit\":30,"
                + "\"tpmLimit\":30000,\"allowedModels\":[\"" + modelA + "\"]}";
        HttpResponse<String> planCreated = postJson(port, "/api/ops/plans", ops.token(), planBody);
        assertThat(planCreated.statusCode()).isEqualTo(201);
        JsonNode plan = json(planCreated.body());
        long planId = plan.get("id").asLong();
        planIds.add(planId);
        assertThat(plan.get("allowedModels").get(0).asText()).isEqualTo(modelA);
        assertThat(get(port, "/api/payment/products", reader.token(), null).body())
                .contains(planCode)
                .contains("1234");

        HttpResponse<String> planPatched = patch(
                port,
                "/api/ops/plans/" + planId,
                ops.token(),
                "{\"name\":\"改名套餐\",\"priceCents\":1500,\"status\":\"INACTIVE\"}");
        assertThat(planPatched.statusCode()).isEqualTo(200);
        assertThat(json(planPatched.body()).get("status").asText()).isEqualTo("INACTIVE");
        assertThat(get(port, "/api/payment/products", reader.token(), null).body())
                .doesNotContain(planCode);
        assertThat(get(port, "/api/ops/plans", ops.token(), null).body())
                .contains(planCode)
                .contains("改名套餐");
        assertThat(postJson(port, "/api/ops/plans", ops.token(), planBody).statusCode())
                .isEqualTo(409);
        assertThat(postJson(
                                port,
                                "/api/ops/plans",
                                ops.token(),
                                planBody.replace(planCode, "it-plan-invalid-" + unique())
                                        .replace("\"periodDays\":30", "\"periodDays\":0"))
                        .statusCode())
                .isEqualTo(400);

        String packBody =
                "{\"code\":\"" + packCode + "\",\"name\":\"集成测试包\",\"priceCents\":500," + "\"includedMicros\":1000000}";
        HttpResponse<String> packCreated = postJson(port, "/api/ops/credit-packs", ops.token(), packBody);
        assertThat(packCreated.statusCode()).isEqualTo(201);
        long packId = json(packCreated.body()).get("id").asLong();
        packIds.add(packId);
        assertThat(get(port, "/api/payment/products", reader.token(), null).body())
                .contains(packCode);
        HttpResponse<String> packPatched = patch(
                port,
                "/api/ops/credit-packs/" + packId,
                ops.token(),
                "{\"includedMicros\":2000000,\"status\":\"INACTIVE\"}");
        assertThat(packPatched.statusCode()).isEqualTo(200);
        assertThat(json(packPatched.body()).get("includedMicros").asLong()).isEqualTo(2_000_000L);
        assertThat(get(port, "/api/payment/products", reader.token(), null).body())
                .doesNotContain(packCode);
        assertThat(postJson(port, "/api/ops/credit-packs", ops.token(), packBody)
                        .statusCode())
                .isEqualTo(409);
        assertThat(patch(port, "/api/ops/credit-packs/99999999", ops.token(), "{\"status\":\"INACTIVE\"}")
                        .statusCode())
                .isEqualTo(404);

        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action IN ('PLAN_CREATE','PLAN_UPDATE',"
                                + "'CREDIT_PACK_CREATE','CREDIT_PACK_UPDATE') AND actor_id = ? "
                                + "AND CAST(after_json AS CHAR) LIKE '%SUCCESS%'",
                        Integer.class, Long.toString(ops.userId())))
                .isEqualTo(4);
    }

    @Test
    void walletAdjustmentEnforcesLimitsReasonIdempotencyHoldGuardAndInTransactionAudit() throws Exception {
        Session reader = register("adjust-reader");
        Session ops = registerOps("adjust-ops");
        String key1 = "adj-" + unique();
        HttpResponse<String> credited = postJson(
                port,
                "/api/ops/wallet-adjustments",
                ops.token(),
                "{\"userId\":" + reader.userId() + ",\"bucket\":\"PACK\",\"amountMicros\":1000,\"reason\":\"补偿测试\"}",
                Map.of("Idempotency-Key", key1));
        assertThat(credited.statusCode()).isEqualTo(201);
        JsonNode adjusted = json(credited.body());
        String group = adjusted.get("entryGroup").asText();
        assertThat(group).hasSize(32);
        assertThat(adjusted.get("amountMicros").asLong()).isEqualTo(1000L);
        assertThat(packBalance(reader.userId())).isEqualTo(1000L);
        assertThat(jdbc.queryForObject(
                        "SELECT COALESCE(SUM(amount_micros), 0) FROM ledger_entries WHERE entry_group = ?",
                        Long.class,
                        group))
                .isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ledger_entries e JOIN ledger_accounts a ON a.id = e.account_id "
                                + "WHERE e.entry_group = ? AND e.entry_type = 'ADJUST' AND a.account_type IN "
                                + "('USER_PACK','SYS_ADJUSTMENT')",
                        Integer.class,
                        group))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'WALLET_ADJUST' AND target_id = ? "
                                + "AND CAST(after_json AS CHAR) LIKE '%SUCCESS%'",
                        Integer.class, Long.toString(reader.userId())))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'WALLET_ADJUST_BOOKED' "
                                + "AND target_type = 'LEDGER_GROUP' AND target_id = ? AND actor_id = ?",
                        Integer.class,
                        group,
                        Long.toString(ops.userId())))
                .isEqualTo(1);

        // Replay with the same Idempotency-Key returns the stored result without a second ledger pair.
        HttpResponse<String> replay = postJson(
                port,
                "/api/ops/wallet-adjustments",
                ops.token(),
                "{\"userId\":" + reader.userId() + ",\"bucket\":\"PACK\",\"amountMicros\":1000,\"reason\":\"补偿测试\"}",
                Map.of("Idempotency-Key", key1));
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(json(replay.body()).get("entryGroup").asText()).isEqualTo(group);
        assertThat(packBalance(reader.userId())).isEqualTo(1000L);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ledger_entries WHERE entry_group = ?", Integer.class, group))
                .isEqualTo(2);
        // OPS-4: the replay is audited as REPLAYED, never as a second SUCCESS.
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'WALLET_ADJUST' AND target_id = ? "
                                + "AND CAST(after_json AS CHAR) LIKE '%REPLAYED%'",
                        Integer.class, Long.toString(reader.userId())))
                .isEqualTo(1);

        // OPS-5: an operator cannot adjust their own wallet.
        HttpResponse<String> self = postJson(
                port,
                "/api/ops/wallet-adjustments",
                ops.token(),
                "{\"userId\":" + ops.userId() + ",\"bucket\":\"PACK\",\"amountMicros\":1000,\"reason\":\"给自己加款\"}",
                Map.of("Idempotency-Key", "adj-self-" + unique()));
        assertThat(self.statusCode()).isEqualTo(409);
        assertThat(json(self.body()).get("error").get("code").asText()).isEqualTo("SELF_ADJUSTMENT_FORBIDDEN");

        // OPS-4: reusing the same Idempotency-Key for a different payload is rejected.
        HttpResponse<String> reusedKey = postJson(
                port,
                "/api/ops/wallet-adjustments",
                ops.token(),
                "{\"userId\":" + reader.userId()
                        + ",\"bucket\":\"PACK\",\"amountMicros\":2000,\"reason\":\"换了金额复用同一个键\"}",
                Map.of("Idempotency-Key", key1));
        assertThat(reusedKey.statusCode()).isEqualTo(409);
        assertThat(json(reusedKey.body()).get("error").get("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(packBalance(reader.userId())).isEqualTo(1000L);

        // Negative adjustment within available works and keeps the pair balanced.
        HttpResponse<String> debited = postJson(
                port,
                "/api/ops/wallet-adjustments",
                ops.token(),
                "{\"userId\":" + reader.userId() + ",\"bucket\":\"PACK\",\"amountMicros\":-400,\"reason\":\"冲正测试\"}",
                Map.of("Idempotency-Key", "adj-" + unique()));
        assertThat(debited.statusCode()).isEqualTo(201);
        assertThat(packBalance(reader.userId())).isEqualTo(600L);
        String debitGroup = json(debited.body()).get("entryGroup").asText();
        assertThat(jdbc.queryForObject(
                        "SELECT COALESCE(SUM(amount_micros), 0) FROM ledger_entries WHERE entry_group = ?",
                        Long.class,
                        debitGroup))
                .isZero();

        // Hold guard: with 500 held only 100 is available, so a -200 adjustment is refused.
        String requestId =
                "adjhold" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        requestIds.add(requestId);
        transactionTemplate.executeWithoutResult(status -> walletService.hold(
                reader.userId(), requestId, Micros.of(500L), Instant.now().plus(3600, ChronoUnit.SECONDS)));
        int ledgerBefore = jdbc.queryForObject("SELECT COUNT(*) FROM ledger_entries", Integer.class);
        HttpResponse<String> blocked = postJson(
                port,
                "/api/ops/wallet-adjustments",
                ops.token(),
                "{\"userId\":" + reader.userId() + ",\"bucket\":\"PACK\",\"amountMicros\":-200,\"reason\":\"不应通过\"}",
                Map.of("Idempotency-Key", "adj-" + unique()));
        assertThat(blocked.statusCode()).isEqualTo(409);
        assertThat(json(blocked.body()).get("error").get("code").asText()).isEqualTo("ADJUSTMENT_EXCEEDS_AVAILABLE");
        assertThat(packBalance(reader.userId())).isEqualTo(600L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ledger_entries", Integer.class))
                .isEqualTo(ledgerBefore);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'WALLET_ADJUST' AND target_id = ? "
                                + "AND CAST(after_json AS CHAR) LIKE '%ADJUSTMENT_EXCEEDS_AVAILABLE%'",
                        Integer.class, Long.toString(reader.userId())))
                .isGreaterThanOrEqualTo(1);

        // Validation: blank reason, zero amount, over cap, missing key, unknown user, reader caller.
        assertThat(postJson(
                                port,
                                "/api/ops/wallet-adjustments",
                                ops.token(),
                                "{\"userId\":" + reader.userId()
                                        + ",\"bucket\":\"PACK\",\"amountMicros\":10,\"reason\":\"  \"}",
                                Map.of("Idempotency-Key", "adj-" + unique()))
                        .statusCode())
                .isEqualTo(400);
        assertThat(postJson(
                                port,
                                "/api/ops/wallet-adjustments",
                                ops.token(),
                                "{\"userId\":" + reader.userId()
                                        + ",\"bucket\":\"PACK\",\"amountMicros\":0,\"reason\":\"x\"}",
                                Map.of("Idempotency-Key", "adj-" + unique()))
                        .statusCode())
                .isEqualTo(400);
        assertThat(postJson(
                                port,
                                "/api/ops/wallet-adjustments",
                                ops.token(),
                                "{\"userId\":" + reader.userId()
                                        + ",\"bucket\":\"PACK\",\"amountMicros\":100000001,\"reason\":\"x\"}",
                                Map.of("Idempotency-Key", "adj-" + unique()))
                        .statusCode())
                .isEqualTo(400);
        assertThat(postJson(
                                port,
                                "/api/ops/wallet-adjustments",
                                ops.token(),
                                "{\"userId\":" + reader.userId()
                                        + ",\"bucket\":\"PACK\",\"amountMicros\":10,\"reason\":\"x\"}")
                        .statusCode())
                .isEqualTo(400);
        assertThat(postJson(
                                port,
                                "/api/ops/wallet-adjustments",
                                ops.token(),
                                "{\"userId\":99999999,\"bucket\":\"PACK\",\"amountMicros\":10,\"reason\":\"x\"}",
                                Map.of("Idempotency-Key", "adj-" + unique()))
                        .statusCode())
                .isEqualTo(404);
        assertThat(postJson(
                                port,
                                "/api/ops/wallet-adjustments",
                                reader.token(),
                                "{\"userId\":" + reader.userId()
                                        + ",\"bucket\":\"PACK\",\"amountMicros\":10,\"reason\":\"x\"}",
                                Map.of("Idempotency-Key", "adj-" + unique()))
                        .statusCode())
                .isEqualTo(403);
        assertThat(packBalance(reader.userId())).isEqualTo(600L);
    }

    @Test
    void userStatusDisableRevokesTokensAndGuardsSelfDisable() throws Exception {
        Session reader = register("user-status");
        Session ops = registerOps("user-status-ops");
        HttpResponse<String> tokenResp =
                postJson(port, "/api/service-tokens", reader.token(), "{\"name\":\"status-test\"}");
        String serviceToken = json(tokenResp.body()).get("token").asText();
        assertThat(get(port, "/v1/models", serviceToken, null).statusCode()).isEqualTo(200);

        HttpResponse<String> selfDisable = patch(
                port,
                "/api/ops/users/" + ops.userId() + "/status",
                ops.token(),
                "{\"status\":\"DISABLED\",\"reason\":\"自禁用\"}");
        assertThat(selfDisable.statusCode()).isEqualTo(409);

        HttpResponse<String> disabled = patch(
                port,
                "/api/ops/users/" + reader.userId() + "/status",
                ops.token(),
                "{\"status\":\"DISABLED\",\"reason\":\"违规测试\"}");
        assertThat(disabled.statusCode()).isEqualTo(200);
        assertThat(json(disabled.body()).get("status").asText()).isEqualTo("DISABLED");
        // AUTH-1: the disabled account's already-issued access token stops working immediately.
        assertThat(get(port, "/api/me/sessions", reader.token(), null).statusCode())
                .isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT status FROM users WHERE id = ?", String.class, reader.userId()))
                .isEqualTo("DISABLED");
        assertThat(get(port, "/v1/models", serviceToken, null).statusCode()).isEqualTo(401);
        HttpResponse<String> loginDisabled = postJson(
                port,
                "/api/auth/login",
                null,
                "{\"email\":\"" + reader.email() + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(loginDisabled.statusCode()).isEqualTo(403);
        HttpResponse<String> refreshDisabled =
                postJson(port, "/api/auth/refresh", null, "{\"refreshToken\":\"" + reader.refreshToken() + "\"}");
        assertThat(refreshDisabled.statusCode()).isIn(400, 401);

        HttpResponse<String> unknown = patch(
                port, "/api/ops/users/99999999/status", ops.token(), "{\"status\":\"DISABLED\",\"reason\":\"x\"}");
        assertThat(unknown.statusCode()).isEqualTo(404);
        HttpResponse<String> blankReason = patch(
                port,
                "/api/ops/users/" + reader.userId() + "/status",
                ops.token(),
                "{\"status\":\"ACTIVE\",\"reason\":\" \"}");
        assertThat(blankReason.statusCode()).isEqualTo(400);

        HttpResponse<String> enabled = patch(
                port,
                "/api/ops/users/" + reader.userId() + "/status",
                ops.token(),
                "{\"status\":\"ACTIVE\",\"reason\":\"申诉通过\"}");
        assertThat(enabled.statusCode()).isEqualTo(200);
        HttpResponse<String> loginOk = postJson(
                port,
                "/api/auth/login",
                null,
                "{\"email\":\"" + reader.email() + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(loginOk.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'USER_STATUS_UPDATE' AND target_id = ? "
                                + "AND CAST(after_json AS CHAR) LIKE '%SUCCESS%'",
                        Integer.class, Long.toString(reader.userId())))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'USER_STATUS_UPDATE' AND target_id = ? "
                                + "AND CAST(after_json AS CHAR) LIKE '%CONFLICT%'",
                        Integer.class, Long.toString(ops.userId())))
                .isEqualTo(1);
    }

    @Test
    void opsQueriesListOrdersRefundsRequestsUsersAndAuditLogs() throws Exception {
        Session reader = register("ops-query-reader");
        Session ops = registerOps("ops-query-ops");
        String orderNo = "bfpay_it" + unique();
        orderNos.add(orderNo);
        Instant now = Instant.now();
        jdbc.update(
                "INSERT INTO payment_orders (order_no, user_id, product_type, product_code, amount_fen, included_micros, "
                        + "status, channel, expire_at, paid_at, idempotency_key, created_at, updated_at) "
                        + "VALUES (?, ?, 'PACK', 'it-pack', 100, 1000000, 'PAID', 'virtualpay', ?, ?, 'k', ?, ?)",
                orderNo,
                reader.userId(),
                Timestamp.from(now),
                Timestamp.from(now),
                Timestamp.from(now),
                Timestamp.from(now));
        String refundNo = "brf_it" + unique();
        refundNos.add(refundNo);
        jdbc.update(
                "INSERT INTO refund_orders (refund_no, order_no, user_id, amount_fen, reason, status, created_at, finished_at) "
                        + "VALUES (?, ?, ?, 100, '测试退款', 'SUCCESS', ?, ?)",
                refundNo,
                orderNo,
                reader.userId(),
                Timestamp.from(now),
                Timestamp.from(now));
        String requestId = "oq" + UUID.randomUUID().toString().replace("-", "").substring(0, 30);
        requestIds.add(requestId);
        jdbc.update(
                "INSERT INTO chat_requests (request_id, user_id, model, stream, status, settle_status, hold_micros, "
                        + "cost_micros, created_at, finished_at) VALUES (?, ?, 'q-model', 0, 'COMPLETED', 'SETTLED', 10, 10, ?, ?)",
                requestId,
                reader.userId(),
                Timestamp.from(now),
                Timestamp.from(now));

        JsonNode orders = json(get(port, "/api/ops/orders?userId=" + reader.userId(), ops.token(), null)
                .body());
        assertThat(orders.get("items").size()).isEqualTo(1);
        assertThat(orders.get("items").get(0).get("orderNo").asText()).isEqualTo(orderNo);
        assertThat(orders.get("items").get(0).get("userId").asLong()).isEqualTo(reader.userId());
        assertThat(orders.get("nextBeforeId").isNull()).isTrue();

        JsonNode refunds = json(get(port, "/api/ops/refunds?orderNo=" + orderNo, ops.token(), null)
                .body());
        assertThat(refunds.get("items").size()).isEqualTo(1);
        assertThat(refunds.get("items").get(0).get("refundNo").asText()).isEqualTo(refundNo);
        assertThat(refunds.get("items").get(0).get("reason").asText()).isEqualTo("测试退款");

        JsonNode requests =
                json(get(port, "/api/ops/requests?userId=" + reader.userId() + "&limit=5", ops.token(), null)
                        .body());
        assertThat(requests.get("items").size()).isEqualTo(1);
        assertThat(requests.get("items").get(0).get("requestId").asText()).isEqualTo(requestId);
        assertThat(requests.get("items").get(0).get("userId").asLong()).isEqualTo(reader.userId());
        assertThat(get(port, "/api/ops/requests?limit=201", ops.token(), null).statusCode())
                .isEqualTo(400);

        // A reader quoting the requestId from their usage detail can be located exactly by ops.
        JsonNode byRequestId = json(get(port, "/api/ops/requests?requestId=" + requestId, ops.token(), null)
                .body());
        assertThat(byRequestId.get("items").size()).isEqualTo(1);
        assertThat(byRequestId.get("items").get(0).get("requestId").asText()).isEqualTo(requestId);
        assertThat(byRequestId.get("items").get(0).get("costMicros").isNumber()).isTrue();
        JsonNode unknownRequestId =
                json(get(port, "/api/ops/requests?requestId=bfreq_does_not_exist", ops.token(), null)
                        .body());
        assertThat(unknownRequestId.get("items").size()).isZero();
        assertThat(get(port, "/api/ops/requests?requestId=" + requestId, reader.token(), null)
                        .statusCode())
                .isEqualTo(403);

        JsonNode users = json(get(port, "/api/ops/users?query=" + reader.email(), ops.token(), null)
                .body());
        assertThat(users.get("items").size()).isEqualTo(1);
        assertThat(users.get("items").get(0).get("email").asText()).isEqualTo(reader.email());

        JsonNode audits = json(get(port, "/api/ops/audit-logs?limit=10&action=USER_STATUS_UPDATE", ops.token(), null)
                .body());
        assertThat(audits.get("items").isArray()).isTrue();
        assertThat(get(port, "/api/ops/audit-logs?limit=0", ops.token(), null).statusCode())
                .isEqualTo(400);
    }

    @Test
    void lastActiveOpsCannotBeDisabledAndOldAccessTokenIsRejected() throws Exception {
        Session opsA = registerOps("last-ops-a");
        Session opsB = registerOps("last-ops-b");

        HttpResponse<String> disabledB = patch(
                port,
                "/api/ops/users/" + opsB.userId() + "/status",
                opsA.token(),
                "{\"status\":\"DISABLED\",\"reason\":\"轮岗交接\"}");
        assertThat(disabledB.statusCode()).isEqualTo(200);
        // AUTH-1: the disabled operator's existing access token is rejected immediately.
        assertThat(get(port, "/api/ops/overview", opsB.token(), null).statusCode())
                .isEqualTo(401);

        // opsA is the last active OPS account: it cannot be disabled and stays operational.
        HttpResponse<String> selfDisable = patch(
                port,
                "/api/ops/users/" + opsA.userId() + "/status",
                opsA.token(),
                "{\"status\":\"DISABLED\",\"reason\":\"退出\"}");
        assertThat(selfDisable.statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT status FROM users WHERE id = ?", String.class, opsA.userId()))
                .isEqualTo("ACTIVE");
        assertThat(get(port, "/api/ops/overview", opsA.token(), null).statusCode())
                .isEqualTo(200);
    }

    @Test
    void concurrentChannelDisablesKeepAtLeastOneActiveChannel() throws Exception {
        Session ops = registerOps("ch-race-ops");
        List<Long> otherActive =
                jdbc.queryForList("SELECT id FROM upstream_channels WHERE status = 'ACTIVE'", Long.class);
        try {
            for (Long id : otherActive) {
                jdbc.update("UPDATE upstream_channels SET status = 'DISABLED' WHERE id = ?", id);
            }
            long first = createChannel(ops, "race-a-" + unique());
            long second = createChannel(ops, "race-b-" + unique());
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch start = new CountDownLatch(1);
            try {
                Future<Integer> f1 = pool.submit(() -> {
                    start.await();
                    return patch(port, "/api/ops/channels/" + first, ops.token(), "{\"status\":\"DISABLED\"}")
                            .statusCode();
                });
                Future<Integer> f2 = pool.submit(() -> {
                    start.await();
                    return patch(port, "/api/ops/channels/" + second, ops.token(), "{\"status\":\"DISABLED\"}")
                            .statusCode();
                });
                start.countDown();
                // OPS-10: optimistic locking + the last-channel guard leave exactly one success and one 409.
                assertThat(List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(200, 409);
            } finally {
                pool.shutdownNow();
            }
            assertThat(jdbc.queryForObject(
                            "SELECT COUNT(*) FROM upstream_channels WHERE status = 'ACTIVE' AND id IN (?, ?)",
                            Integer.class,
                            first,
                            second))
                    .isEqualTo(1);
        } finally {
            for (Long id : otherActive) {
                jdbc.update("UPDATE upstream_channels SET status = 'ACTIVE' WHERE id = ?", id);
            }
        }
    }

    private long createChannel(Session ops, String model) throws Exception {
        HttpResponse<String> created = postJson(
                port,
                "/api/ops/channels",
                ops.token(),
                "{\"provider\":\"it-provider\",\"baseUrl\":\"http://127.0.0.1:18099/v1/\","
                        + "\"apiKey\":\"sk-race-key-abcd\",\"models\":[{\"id\":\"" + model
                        + "\",\"displayName\":\"Race\",\"contextWindow\":8192,\"maxOutputTokens\":1024}],"
                        + "\"weight\":10,\"maxConcurrency\":2}");
        assertThat(created.statusCode()).isEqualTo(201);
        long id = json(created.body()).get("id").asLong();
        channelIds.add(id);
        return id;
    }

    private HttpResponse<String> patch(int port, String path, String token, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(java.net.URI.create("http://127.0.0.1:" + port + path))
                .timeout(java.time.Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private long packBalance(long userId) {
        Long value =
                jdbc.queryForObject("SELECT pack_balance_micros FROM wallets WHERE user_id = ?", Long.class, userId);
        return value == null ? 0L : value;
    }

    private Session register(String prefix) throws Exception {
        String email = uniqueEmail(prefix);
        HttpResponse<String> response = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json(response.body());
        long userId = body.get("user").get("id").asLong();
        userIds.add(userId);
        return new Session(
                userId,
                email,
                body.get("accessToken").asText(),
                body.get("refreshToken").asText());
    }

    private Session registerOps(String prefix) throws Exception {
        Session session = register(prefix);
        jdbc.update("UPDATE users SET role = 'OPS' WHERE id = ?", session.userId());
        HttpResponse<String> login = postJson(
                port,
                "/api/auth/login",
                null,
                "{\"email\":\"" + session.email() + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(login.statusCode()).isEqualTo(200);
        JsonNode body = json(login.body());
        assertThat(body.get("user").get("role").asText()).isEqualTo("OPS");
        return new Session(
                session.userId(),
                session.email(),
                body.get("accessToken").asText(),
                body.get("refreshToken").asText());
    }

    private static String unique() {
        return UUID.randomUUID().toString().substring(0, 10);
    }

    private record Session(long userId, String email, String token, String refreshToken) {}
}
