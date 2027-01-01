package com.bookfriend.gateway.notify;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static com.bookfriend.gateway.support.WebTestSupport.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.outbox.OutboxRelay;
import com.bookfriend.gateway.support.DbCleanup;
import com.bookfriend.gateway.wallet.model.Bucket;
import com.bookfriend.gateway.wallet.service.WalletService;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.Message;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real RocketMQ integration (requires local broker on 127.0.0.1:9876 — started by CI and local
 * verify script): outbox relay claims rows and publishes, consumer creates inbox notifications
 * idempotently, and SETTLEMENT_RETRY replays a held request exactly once.
 */
@Tag("integration")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "bf.gateway.mq.enabled=true",
            "bf.gateway.jobs.outbox-relay-enabled=false",
            "bf.gateway.notify.low-balance-micros=999999999"
        })
@ActiveProfiles("test")
@AutoConfigureObservability
class MqOutboxIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";
    private static final String SUFFIX = UUID.randomUUID().toString().substring(0, 8);

    @DynamicPropertySource
    static void mqProperties(DynamicPropertyRegistry registry) {
        registry.add("bf.gateway.mq.producer-group", () -> "bf_gw_pub_it_" + SUFFIX);
        registry.add("bf.gateway.mq.consumer-group", () -> "bf_gw_sub_it_" + SUFFIX);
        registry.add("bf.gateway.mq.payment-topic", () -> "bf_payment_events_it_" + SUFFIX);
        registry.add("bf.gateway.mq.settlement-retry-topic", () -> "bf_settlement_retry_it_" + SUFFIX);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    OutboxRelay outboxRelay;

    @Autowired
    DefaultMQProducer producer;

    @Autowired
    WalletService walletService;

    @Autowired
    TransactionTemplate transactionTemplate;

    private final List<Long> userIds = new ArrayList<>();

    @BeforeEach
    void cleanTables() {
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM notifications");
    }

    @AfterEach
    void cleanUp() {
        for (Long userId : userIds) {
            DbCleanup.deleteUser(jdbc, userId);
        }
    }

    @Test
    void paymentEventIsRelayedConsumedIntoNotificationsAndDeduplicated() throws Exception {
        Session session = register("mq-pay");
        String orderNo = "bfpay_mq_" + SUFFIX;
        String payload =
                "{\"eventType\":\"PAYMENT_SUCCEEDED\",\"orderNo\":\"" + orderNo + "\",\"userId\":" + session.userId()
                        + ",\"productType\":\"PACK\",\"productCode\":\"pack-x\",\"amountFen\":1000,"
                        + "\"includedMicros\":2000000,\"source\":\"CALLBACK\"}";
        jdbc.update(
                "INSERT INTO outbox_events (event_type, aggregate_type, aggregate_id, payload_json, status, "
                        + "attempts, next_attempt_at, created_at) VALUES ('PAYMENT_SUCCEEDED', 'PAYMENT_ORDER', ?, "
                        + "CAST(? AS JSON), 'PENDING', 0, ?, ?)",
                orderNo,
                payload,
                Timestamp.from(Instant.now().minusSeconds(1)),
                Timestamp.from(Instant.now()));

        assertThat(outboxRelay.relayDue()).isEqualTo(1);
        var outbox = jdbc.queryForMap(
                "SELECT status, published_at, attempts FROM outbox_events WHERE aggregate_id = ?", orderNo);
        assertThat(outbox.get("status")).isEqualTo("PUBLISHED");
        assertThat(outbox.get("published_at")).isNotNull();

        waitUntil(
                () -> jdbc.queryForObject(
                                        "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = 'PAYMENT_OK'",
                                        Integer.class,
                                        session.userId())
                                == 1
                        && jdbc.queryForObject(
                                        "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = 'LOW_BALANCE'",
                                        Integer.class,
                                        session.userId())
                                == 1,
                30_000);
        assertThat(jdbc.queryForObject(
                        "SELECT dedupe_key FROM notifications WHERE kind = 'PAYMENT_OK' AND user_id = ?",
                        String.class,
                        session.userId()))
                .isEqualTo("payment_ok:" + orderNo);
        assertThat(jdbc.queryForObject(
                        "SELECT dedupe_key FROM notifications WHERE kind = 'LOW_BALANCE' AND user_id = ?",
                        String.class,
                        session.userId()))
                .startsWith("low_balance:" + session.userId() + ":");

        HttpResponse<String> inbox = get(port, "/api/notifications", session.accessToken(), null);
        assertThat(inbox.statusCode()).isEqualTo(200);
        assertThat(inbox.body()).contains("PAYMENT_OK").contains("LOW_BALANCE");
        assertThat(json(inbox.body()).get("unreadCount").asInt()).isEqualTo(2);

        // duplicate delivery on the same topic stays idempotent (dedupe_key)
        Message duplicate = new Message("bf_payment_events_it_" + SUFFIX, payload.getBytes(StandardCharsets.UTF_8));
        duplicate.setKeys(orderNo);
        producer.send(duplicate);
        Thread.sleep(1500);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notifications WHERE user_id = ?", Integer.class, session.userId()))
                .isEqualTo(2);
    }

    @Test
    void settlementRetryReplaysHeldRequestOnceAndIsIdempotentOnRedelivery() throws Exception {
        Session session = register("mq-settle");
        transactionTemplate.executeWithoutResult(status ->
                walletService.applyGrant(session.userId(), Bucket.PACK, Micros.of(10_000), "TEST_GRANT", "mq test"));
        String requestId =
                "bfreq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
        transactionTemplate.executeWithoutResult(status -> walletService.hold(
                session.userId(), requestId, Micros.of(5_000), Instant.now().plusSeconds(600)));
        jdbc.update(
                "INSERT INTO chat_requests (request_id, user_id, model, stream, status, settle_status, hold_micros, "
                        + "created_at) VALUES (?, ?, 'bf-mock-1', 1, 'STREAMING', 'HELD', 5000, NOW(3))",
                requestId,
                session.userId());
        String retryPayload = "{\"requestId\":\"" + requestId + "\",\"userId\":" + session.userId()
                + ",\"promptTokens\":100,\"completionTokens\":50,\"usageSource\":\"UPSTREAM\","
                + "\"status\":\"COMPLETED\",\"errorCode\":null,\"upstreamStatus\":200,\"ttftMs\":12,"
                + "\"totalMs\":34,\"costMicros\":600}";
        insertSettlementRetry(requestId, retryPayload);

        assertThat(outboxRelay.relayDue()).isEqualTo(1);
        // The settlement-retry topic is created on first send and consumers refresh routes every
        // ~30s, so a cold broker (CI) can take longer than 20s before the first delivery.
        waitUntil(
                () -> "SETTLED"
                        .equals(jdbc.queryForObject(
                                "SELECT settle_status FROM chat_requests WHERE request_id = ?",
                                String.class,
                                requestId)),
                60_000);
        assertThat(jdbc.queryForObject(
                        "SELECT cost_micros FROM chat_requests WHERE request_id = ?", Long.class, requestId))
                .isEqualTo(600L);
        assertThat(jdbc.queryForObject("SELECT status FROM holds WHERE request_id = ?", String.class, requestId))
                .isEqualTo("SETTLED");
        assertThat(jdbc.queryForObject(
                        "SELECT pack_balance_micros FROM wallets WHERE user_id = ?", Long.class, session.userId()))
                .isEqualTo(9_400L);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ledger_entries WHERE entry_type = 'CONSUMPTION' AND request_id = ?",
                        Integer.class,
                        requestId))
                .isEqualTo(2);

        // redelivery of the same request id must not charge twice
        insertSettlementRetry(requestId, retryPayload);
        assertThat(outboxRelay.relayDue()).isEqualTo(1);
        waitUntil(
                () -> "PUBLISHED"
                        .equals(jdbc.queryForObject(
                                "SELECT status FROM outbox_events ORDER BY id DESC LIMIT 1", String.class)),
                60_000);
        Thread.sleep(1500);
        assertThat(jdbc.queryForObject(
                        "SELECT pack_balance_micros FROM wallets WHERE user_id = ?", Long.class, session.userId()))
                .isEqualTo(9_400L);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ledger_entries WHERE entry_type = 'CONSUMPTION' AND request_id = ?",
                        Integer.class,
                        requestId))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject(
                        "SELECT cost_micros FROM chat_requests WHERE request_id = ?", Long.class, requestId))
                .isEqualTo(600L);
    }

    private void insertSettlementRetry(String requestId, String payload) {
        jdbc.update(
                "INSERT INTO outbox_events (event_type, aggregate_type, aggregate_id, payload_json, status, "
                        + "attempts, next_attempt_at, created_at) VALUES ('SETTLEMENT_RETRY', 'CHAT_REQUEST', ?, "
                        + "CAST(? AS JSON), 'PENDING', 0, ?, ?)",
                requestId,
                payload,
                Timestamp.from(Instant.now().minusSeconds(1)),
                Timestamp.from(Instant.now()));
    }

    private Session register(String prefix) throws Exception {
        String email = uniqueEmail(prefix);
        HttpResponse<String> response = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json(response.body());
        long userId = body.get("user").get("id").asLong();
        userIds.add(userId);
        return new Session(userId, body.get("accessToken").asText());
    }

    private record Session(long userId, String accessToken) {}
}
