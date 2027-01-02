package com.bookfriend.gateway.payment;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.billing.mapper.CreditPackMapper;
import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.model.CreditPackRow;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.payment.channel.VirtualPaySigner;
import com.bookfriend.gateway.payment.mapper.PaymentOrderMapper;
import com.bookfriend.gateway.payment.mapper.RefundOrderMapper;
import com.bookfriend.gateway.payment.model.RefundOrderRow;
import com.bookfriend.gateway.payment.service.PaymentMaintenanceService;
import com.bookfriend.gateway.payment.service.PaymentReconciliationService;
import com.bookfriend.gateway.support.DbCleanup;
import com.bookfriend.gateway.support.StubVirtualPay;
import com.bookfriend.gateway.wallet.service.WalletService;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import java.security.PrivateKey;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/** End-to-end payment tests (PAY-01..18 subset) against real MySQL/Redis + loopback VirtualPay stub. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class PaymentIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";
    private static final String MERCHANT_PUBLIC_KEY =
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEArpu/XVW69Y2IrckQR/KqryMO8T0mvGl3dzGaqbIYyvD7BjE6w1RQtgYpoCFW6sJrK0j/j4g1N2pylXbels410OigXS7v9PTtDrv4verRACMIqDmkQtltYPV2TJUTGsgko/if/2Ink6sKPQ8KNjmcopNvsRiLSR148GXMigpCATz6Gt6XDmCXwERo2D05Ax8LgsHy38etwPtPgEkJsQabilMgyGzWv4WFm4Y8CwsCoARsyA6NwNk2Md1GlUbAUOCXIwYxHW3jA0MidtXleHkpTCHjWaNSP2cindDHRZvjMUFoLV6cr+0FjLFM6KZLINCbmN71tQ7zzJ5O9g7wXNxLzwIDAQAB";
    private static final long PACK_PRICE_FEN = 1000L;
    private static final long PACK_INCLUDED_MICROS = 2_000_000L;

    private static final StubVirtualPay STUB = createStub();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    CreditPackMapper creditPackMapper;

    @Autowired
    PlanMapper planMapper;

    @Autowired
    PaymentOrderMapper orderMapper;

    @Autowired
    RefundOrderMapper refundOrderMapper;

    @Autowired
    PaymentMaintenanceService maintenanceService;

    @Autowired
    PaymentReconciliationService reconciliationService;

    @Autowired
    WalletService walletService;

    @Autowired
    TransactionTemplate transactionTemplate;

    @Value("${bf.gateway.payment.test-only.platform-private-key}")
    String platformPrivateKeyBase64;

    private PrivateKey platformPrivateKey;
    private final List<String> packCodes = new ArrayList<>();
    private final List<String> planCodes = new ArrayList<>();
    private final List<Long> userIds = new ArrayList<>();

    private static StubVirtualPay createStub() {
        try {
            java.security.PublicKey key = VirtualPaySigner.parsePublicKey(MERCHANT_PUBLIC_KEY);
            return new StubVirtualPay(key);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void paymentProperties(DynamicPropertyRegistry registry) {
        registry.add("bf.gateway.payment.virtualpay.base-url", STUB::baseUrl);
    }

    @AfterAll
    static void closeStub() {
        STUB.close();
    }

    @BeforeEach
    void setUp() {
        platformPrivateKey = VirtualPaySigner.parsePrivateKey(platformPrivateKeyBase64);
        jdbc.update("DELETE FROM payment_callbacks");
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM idempotency_keys");
        jdbc.update("DELETE FROM reconciliation_items WHERE kind = 'PAYMENT'");
        jdbc.update("DELETE FROM reconciliation_runs WHERE kind = 'PAYMENT'");
        jdbc.update("DELETE FROM refund_orders");
        jdbc.update("DELETE FROM payment_orders");
        var keys = redis.keys("bf:gw:wh:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
        STUB.reset();
    }

    @AfterEach
    void cleanUp() {
        for (Long userId : userIds) {
            DbCleanup.deleteUser(jdbc, userId);
        }
        for (String code : packCodes) {
            jdbc.update("DELETE FROM credit_packs WHERE code = ?", code);
        }
        for (String code : planCodes) {
            jdbc.update("DELETE FROM plans WHERE code = ?", code);
        }
    }

    // ---------- PAY-03 / catalog ----------

    @Test
    void orderCreationPricesServerSideAndIsIdempotent() throws Exception {
        Session session = register("pay-order");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);

        HttpResponse<String> products = get(port, "/api/payment/products", session.accessToken(), null);
        assertThat(products.statusCode()).isEqualTo(200);
        assertThat(products.body()).contains(packCode);

        HttpResponse<String> first = postJson(
                port,
                "/api/payment/orders",
                session.accessToken(),
                "{\"productCode\":\"" + packCode + "\",\"amountFen\":1}",
                Map.of("Idempotency-Key", "order-key-1"));
        assertThat(first.statusCode()).isEqualTo(201);
        JsonNode order = json(first.body());
        String orderNo = order.get("orderNo").asText();
        assertThat(order.get("amountFen").asLong()).isEqualTo(PACK_PRICE_FEN);
        assertThat(order.get("includedMicros").asLong()).isEqualTo(PACK_INCLUDED_MICROS);
        assertThat(order.get("status").asText()).isEqualTo("PAYING");
        assertThat(order.get("payUrl").asText()).contains("/vp/cashier/");
        assertThat(STUB.requestsTo("/vp/v1/trades")).hasSize(1);
        assertThat(STUB.trade(orderNo).amountFen).isEqualTo(PACK_PRICE_FEN);

        // OPS-4: replay must carry the same payload; the idempotency key is bound to a fingerprint.
        HttpResponse<String> replay = postJson(
                port,
                "/api/payment/orders",
                session.accessToken(),
                "{\"productCode\":\"" + packCode + "\",\"amountFen\":1}",
                Map.of("Idempotency-Key", "order-key-1"));
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(json(replay.body()).get("orderNo").asText()).isEqualTo(orderNo);
        assertThat(STUB.requestsTo("/vp/v1/trades")).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_orders", Integer.class))
                .isEqualTo(1);

        HttpResponse<String> missingKey =
                postJson(port, "/api/payment/orders", session.accessToken(), "{\"productCode\":\"" + packCode + "\"}");
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey.body()).get("error").get("code").asText()).isEqualTo("INVALID_REQUEST");

        HttpResponse<String> unknown = postJson(
                port,
                "/api/payment/orders",
                session.accessToken(),
                "{\"productCode\":\"no-such-product\"}",
                Map.of("Idempotency-Key", "order-key-2"));
        assertThat(unknown.statusCode()).isEqualTo(404);
        assertThat(json(unknown.body()).get("error").get("code").asText()).isEqualTo("PAYMENT_PRODUCT_NOT_FOUND");
    }

    @Test
    void concurrentOrdersWithSameIdempotencyKeyCreateExactlyOneOrder() throws Exception {
        Session session = register("pay-conc");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);
        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return postJson(
                        port,
                        "/api/payment/orders",
                        session.accessToken(),
                        "{\"productCode\":\"" + packCode + "\"}",
                        Map.of("Idempotency-Key", "same-key"));
            }));
        }
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        List<String> orderNos = new ArrayList<>();
        for (Future<HttpResponse<String>> future : futures) {
            HttpResponse<String> response = future.get(15, TimeUnit.SECONDS);
            if (response.statusCode() == 201) {
                orderNos.add(json(response.body()).get("orderNo").asText());
            } else {
                assertThat(response.statusCode()).isEqualTo(409);
                assertThat(json(response.body()).get("error").get("code").asText())
                        .isEqualTo("IDEMPOTENCY_IN_PROGRESS");
            }
        }
        pool.shutdownNow();
        assertThat(orderNos).isNotEmpty();
        assertThat(orderNos.stream().distinct().count()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_orders", Integer.class))
                .isEqualTo(1);
        assertThat(STUB.requestsTo("/vp/v1/trades")).hasSize(1);
    }

    // ---------- PAY-01 / PAY-02 / PAY-12 ----------

    @Test
    void paidCallbackFulfilsOrderWithGrantLedgerAndOutbox() throws Exception {
        Session session = register("pay-ok");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);
        String orderNo = createOrder(session, packCode, "k-" + unique());
        STUB.markPaid(orderNo);

        HttpResponse<String> callback = STUB.fireTradePaidCallback(port, orderNo, platformPrivateKey);
        assertThat(callback.statusCode()).isEqualTo(200);
        assertThat(json(callback.body()).get("code").asText()).isEqualTo("SUCCESS");

        Map<String, Object> order = jdbc.queryForMap("SELECT * FROM payment_orders WHERE order_no = ?", orderNo);
        assertThat(order.get("status")).isEqualTo("PAID");
        assertThat(order.get("paid_at")).isNotNull();
        assertThat(packBalance(session.userId())).isEqualTo(PACK_INCLUDED_MICROS);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE idempotency_key = ? AND source = 'PACK' "
                                + "AND bucket = 'PACK' AND amount_micros = ? AND remaining_micros = ?",
                        Integer.class,
                        "pay:" + orderNo,
                        PACK_INCLUDED_MICROS,
                        PACK_INCLUDED_MICROS))
                .isEqualTo(1);
        assertThat(packLedgerSum(session.userId())).isEqualTo(PACK_INCLUDED_MICROS);
        assertThat(ledgerGroupsBalanced(session.userId())).isTrue();
        Map<String, Object> outbox = jdbc.queryForMap(
                "SELECT status, CAST(payload_json AS CHAR) AS payload FROM outbox_events WHERE aggregate_id = ?",
                orderNo);
        assertThat(jdbc.queryForObject(
                        "SELECT event_type FROM outbox_events WHERE aggregate_id = ?", String.class, orderNo))
                .isEqualTo("PAYMENT_SUCCEEDED");
        assertThat(outbox.get("status")).isEqualTo("PENDING");
        JsonNode payloadNode = json((String) outbox.get("payload"));
        assertThat(payloadNode.get("amountFen").asLong()).isEqualTo(1000L);
        assertThat(payloadNode.get("source").asText()).isEqualTo("CALLBACK");
        assertThat(payloadNode.get("orderNo").asText()).isEqualTo(orderNo);
        Map<String, Object> cb = jdbc.queryForMap(
                "SELECT signature_valid, result, payload_hash FROM payment_callbacks WHERE channel_trade_no = ?",
                STUB.trade(orderNo).tradeNo);
        assertThat(cb.get("signature_valid")).isEqualTo(true);
        assertThat(cb.get("result")).isEqualTo("PROCESSED");
        assertThat(((String) cb.get("payload_hash")).length()).isEqualTo(64);
    }

    @Test
    void duplicateCallbackDeliveredConcurrentlyCreditsOnlyOnce() throws Exception {
        Session session = register("pay-dup");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);
        String orderNo = createOrder(session, packCode, "k-" + unique());
        STUB.markPaid(orderNo);
        String payload = "{\"notifyId\":\"vpnt_dup_1\",\"eventType\":\"TRADE_PAID\",\"tradeNo\":\""
                + STUB.trade(orderNo).tradeNo + "\",\"outTradeNo\":\"" + orderNo + "\",\"amountFen\":1000,"
                + "\"status\":\"PAID\",\"occurredAt\":\"" + Instant.now() + "\"}";

        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                go.await(5, TimeUnit.SECONDS);
                return StubVirtualPay.postCallback(
                        port,
                        payload,
                        "p1",
                        System.currentTimeMillis(),
                        StubVirtualPay.randomHex(12),
                        platformPrivateKey);
            }));
        }
        go.countDown();
        for (Future<HttpResponse<String>> future : futures) {
            HttpResponse<String> response = future.get(15, TimeUnit.SECONDS);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(json(response.body()).get("code").asText()).isEqualTo("SUCCESS");
        }
        pool.shutdownNow();

        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM payment_callbacks WHERE notify_id = 'vpnt_dup_1'", Integer.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE idempotency_key = ?",
                        Integer.class,
                        "pay:" + orderNo))
                .isEqualTo(1);
        assertThat(packBalance(session.userId())).isEqualTo(PACK_INCLUDED_MICROS);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ?", Integer.class, orderNo))
                .isEqualTo(1);
    }

    // ---------- PAY-04 / PAY-05 ----------

    @Test
    void webhookRejectsBadSignatureWrongKidStaleTimestampAndReplay() throws Exception {
        Session session = register("pay-sec");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);
        String orderNo = createOrder(session, packCode, "k-" + unique());
        STUB.markPaid(orderNo);
        String tradeNo = STUB.trade(orderNo).tradeNo;
        String base = "{\"notifyId\":\"%s\",\"eventType\":\"TRADE_PAID\",\"tradeNo\":\"" + tradeNo
                + "\",\"outTradeNo\":\"" + orderNo + "\",\"amountFen\":1000,\"status\":\"PAID\"}";

        PrivateKey strangerKey = strangerKey();
        HttpResponse<String> badSig = StubVirtualPay.postCallback(
                port, base.formatted("vpnt_bad_sig"), "p1", System.currentTimeMillis(), "n1", strangerKey);
        assertThat(badSig.statusCode()).isEqualTo(401);
        assertThat(json(badSig.body()).get("code").asText()).isEqualTo("PAYMENT_SIGNATURE_INVALID");

        HttpResponse<String> wrongKid = StubVirtualPay.postCallback(
                port, base.formatted("vpnt_bad_kid"), "p9", System.currentTimeMillis(), "n2", platformPrivateKey);
        assertThat(wrongKid.statusCode()).isEqualTo(401);
        assertThat(json(wrongKid.body()).get("code").asText()).isEqualTo("PAYMENT_SIGNATURE_INVALID");

        HttpResponse<String> stale = StubVirtualPay.postCallback(
                port,
                base.formatted("vpnt_stale"),
                "p1",
                System.currentTimeMillis() - 600_000L,
                "n3",
                platformPrivateKey);
        assertThat(stale.statusCode()).isEqualTo(401);
        assertThat(json(stale.body()).get("code").asText()).isEqualTo("PAYMENT_SIGNATURE_INVALID");

        long timestamp = System.currentTimeMillis();
        String replayPayload = base.formatted("vpnt_replay");
        HttpResponse<String> ok =
                StubVirtualPay.postCallback(port, replayPayload, "p1", timestamp, "n-fixed", platformPrivateKey);
        assertThat(ok.statusCode()).isEqualTo(200);
        long balanceAfterFirst = packBalance(session.userId());
        assertThat(balanceAfterFirst).isEqualTo(PACK_INCLUDED_MICROS);

        HttpResponse<String> replayed =
                StubVirtualPay.postCallback(port, replayPayload, "p1", timestamp, "n-fixed", platformPrivateKey);
        assertThat(replayed.statusCode()).isEqualTo(401);
        assertThat(json(replayed.body()).get("code").asText()).isEqualTo("PAYMENT_REPLAY_DETECTED");
        assertThat(packBalance(session.userId())).isEqualTo(balanceAfterFirst);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM payment_callbacks WHERE signature_valid = 0 AND result = 'REJECTED_SIGNATURE'",
                        Integer.class))
                .isGreaterThanOrEqualTo(1);
    }

    @Test
    void webhookRejectsUnknownOrderAndAmountTamperingWithoutCrediting() throws Exception {
        Session session = register("pay-tamper");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);
        String orderNo = createOrder(session, packCode, "k-" + unique());
        STUB.markPaid(orderNo);
        String tradeNo = STUB.trade(orderNo).tradeNo;

        String unknownPayload =
                "{\"notifyId\":\"vpnt_unknown_order\",\"eventType\":\"TRADE_PAID\",\"tradeNo\":\"vpt_x\","
                        + "\"outTradeNo\":\"bfpay_missing\",\"amountFen\":1000,\"status\":\"PAID\"}";
        HttpResponse<String> unknown = StubVirtualPay.postCallback(
                port, unknownPayload, "p1", System.currentTimeMillis(), "nu1", platformPrivateKey);
        assertThat(unknown.statusCode()).isEqualTo(404);
        assertThat(json(unknown.body()).get("code").asText()).isEqualTo("PAYMENT_ORDER_NOT_FOUND");
        assertThat(jdbc.queryForObject(
                        "SELECT result FROM payment_callbacks WHERE notify_id = 'vpnt_unknown_order'", String.class))
                .isEqualTo("REJECTED_ORDER_NOT_FOUND");

        String tamperedAmount = "{\"notifyId\":\"vpnt_tampered_amount\",\"eventType\":\"TRADE_PAID\",\"tradeNo\":\""
                + tradeNo + "\",\"outTradeNo\":\"" + orderNo + "\",\"amountFen\":999,\"status\":\"PAID\"}";
        HttpResponse<String> tampered = StubVirtualPay.postCallback(
                port, tamperedAmount, "p1", System.currentTimeMillis(), "nu2", platformPrivateKey);
        assertThat(tampered.statusCode()).isEqualTo(400);
        assertThat(json(tampered.body()).get("code").asText()).isEqualTo("PAYMENT_AMOUNT_MISMATCH");
        assertThat(jdbc.queryForObject(
                        "SELECT result FROM payment_callbacks WHERE notify_id = 'vpnt_tampered_amount'", String.class))
                .isEqualTo("REJECTED_AMOUNT_MISMATCH");

        String unsignedTamper = "{\"notifyId\":\"vpnt_unsigned_tamper\",\"eventType\":\"TRADE_PAID\",\"tradeNo\":\""
                + tradeNo + "\",\"outTradeNo\":\"" + orderNo + "\",\"amountFen\":1000,\"status\":\"PAID\"}";
        PrivateKey stranger = strangerKey();
        HttpResponse<String> forged =
                StubVirtualPay.postCallback(port, unsignedTamper, "p1", System.currentTimeMillis(), "nu3", stranger);
        assertThat(forged.statusCode()).isEqualTo(401);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM payment_callbacks WHERE notify_id = 'vpnt_unsigned_tamper' "
                                + "AND signature_valid = 0 AND result = 'REJECTED_SIGNATURE'",
                        Integer.class))
                .isEqualTo(1);

        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("PAYING");
        assertThat(packBalance(session.userId())).isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE idempotency_key = ?",
                        Integer.class,
                        "pay:" + orderNo))
                .isZero();
    }

    // ---------- PAY-07 / PAY-11 / PAY-08 ----------

    @Test
    void repairJobCompletesMissedCallbackRepaysStaleOrderAndClosesCancelledTrades() throws Exception {
        Session session = register("pay-repair");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);

        // PAY-07: paid at channel but callback lost -> query repair fulfils once
        String lostOrder = createOrder(session, packCode, "k-" + unique());
        STUB.markPaid(lostOrder);
        ageOrder(lostOrder, 600);
        int repaired = maintenanceService.queryPaying();
        assertThat(repaired).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, lostOrder))
                .isEqualTo("PAID");
        assertThat(packBalance(session.userId())).isEqualTo(PACK_INCLUDED_MICROS);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'PAYMENT_SUCCEEDED'",
                        Integer.class,
                        lostOrder))
                .isEqualTo(1);

        // PAY-11: prepay failed -> order left CREATED -> repair prepays with same outTradeNo
        STUB.failNextPrepay(1);
        HttpResponse<String> failed = postJson(
                port,
                "/api/payment/orders",
                session.accessToken(),
                "{\"productCode\":\"" + packCode + "\"}",
                Map.of("Idempotency-Key", "k-fail"));
        assertThat(failed.statusCode()).isEqualTo(503);
        assertThat(json(failed.body()).get("error").get("code").asText()).isEqualTo("PAYMENT_CHANNEL_UNAVAILABLE");
        String staleOrder = jdbc.queryForObject(
                "SELECT order_no FROM payment_orders WHERE status = 'CREATED' ORDER BY id DESC LIMIT 1", String.class);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM payment_orders WHERE user_id = ?", Integer.class, session.userId()))
                .isEqualTo(2);
        ageOrder(staleOrder, 600);
        assertThat(maintenanceService.repairCreated()).isEqualTo(1);
        Map<String, Object> repayed =
                jdbc.queryForMap("SELECT status, channel_trade_no FROM payment_orders WHERE order_no = ?", staleOrder);
        assertThat(repayed.get("status")).isEqualTo("PAYING");
        assertThat((String) repayed.get("channel_trade_no")).startsWith("vpt_");
        assertThat(STUB.trade(staleOrder)).isNotNull();
        // same idempotency key replay reuses the pending order instead of creating a second one
        HttpResponse<String> retry = postJson(
                port,
                "/api/payment/orders",
                session.accessToken(),
                "{\"productCode\":\"" + packCode + "\"}",
                Map.of("Idempotency-Key", "k-fail"));
        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(json(retry.body()).get("orderNo").asText()).isEqualTo(staleOrder);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM payment_orders WHERE user_id = ?", Integer.class, session.userId()))
                .isEqualTo(2);

        // PAY-08: user cancelled at cashier -> channel CLOSED -> query repair closes locally, no credit
        String cancelledOrder = createOrder(session, packCode, "k-" + unique());
        STUB.markClosed(cancelledOrder);
        ageOrder(cancelledOrder, 600);
        maintenanceService.queryPaying();
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM payment_orders WHERE order_no = ?", String.class, cancelledOrder))
                .isEqualTo("CLOSED");
        assertThat(packBalance(session.userId())).isEqualTo(PACK_INCLUDED_MICROS);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE idempotency_key = ?",
                        Integer.class,
                        "pay:" + cancelledOrder))
                .isZero();
    }

    @Test
    void channelUnavailableOrderStaysCreatedAndRetryWithSameKeyReusesIt() throws Exception {
        Session session = register("pay-unavail");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);
        STUB.failNextPrepay(1);
        HttpResponse<String> first = postJson(
                port,
                "/api/payment/orders",
                session.accessToken(),
                "{\"productCode\":\"" + packCode + "\"}",
                Map.of("Idempotency-Key", "retry-key"));
        assertThat(first.statusCode()).isEqualTo(503);
        assertThat(json(first.body()).get("error").get("code").asText()).isEqualTo("PAYMENT_CHANNEL_UNAVAILABLE");
        Map<String, Object> order =
                jdbc.queryForMap("SELECT order_no, status FROM payment_orders WHERE user_id = ?", session.userId());
        assertThat(order.get("status")).isEqualTo("CREATED");

        HttpResponse<String> retry = postJson(
                port,
                "/api/payment/orders",
                session.accessToken(),
                "{\"productCode\":\"" + packCode + "\"}",
                Map.of("Idempotency-Key", "retry-key"));
        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(json(retry.body()).get("orderNo").asText()).isEqualTo(order.get("order_no"));
        assertThat(json(retry.body()).get("status").asText()).isEqualTo("PAYING");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM payment_orders WHERE user_id = ?", Integer.class, session.userId()))
                .isEqualTo(1);
    }

    // ---------- PAY-09 / PAY-10 ----------

    @Test
    void closeJobClosesExpiredOrderAndFulfilsCloseRace() throws Exception {
        Session session = register("pay-close");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);

        String expired = createOrder(session, packCode, "k-" + unique());
        expireOrder(expired);
        assertThat(maintenanceService.closeExpired()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, expired))
                .isEqualTo("CLOSED");
        assertThat(packBalance(session.userId())).isZero();

        String race = createOrder(session, packCode, "k-" + unique());
        expireOrder(race);
        STUB.closeRefusesWithAlreadyPaid(true);
        assertThat(maintenanceService.closeExpired()).isEqualTo(1);
        STUB.closeRefusesWithAlreadyPaid(false);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, race))
                .isEqualTo("PAID");
        assertThat(packBalance(session.userId())).isEqualTo(PACK_INCLUDED_MICROS);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE idempotency_key = ?", Integer.class, "pay:" + race))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, expired))
                .isEqualTo("CLOSED");
    }

    // ---------- PAY-14 / PAY-15 / PAY-16 / PAY-17 ----------

    @Test
    void refundOfUnusedPackClawsBackCreditsAndIsIdempotent() throws Exception {
        Session session = register("pay-refund");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);
        String orderNo = createPaidOrder(session, packCode);
        assertThat(packBalance(session.userId())).isEqualTo(PACK_INCLUDED_MICROS);

        Map<String, String> headers = Map.of("Idempotency-Key", "refund-key-1");
        HttpResponse<String> applied = postJson(
                port,
                "/api/payment/orders/" + orderNo + "/refunds",
                session.accessToken(),
                "{\"reason\":\"未使用\"}",
                headers);
        assertThat(applied.statusCode()).isEqualTo(201);
        JsonNode refund = json(applied.body());
        String refundNo = refund.get("refundNo").asText();
        assertThat(refundNo).startsWith("brf_");
        assertThat(refund.get("status").asText()).isEqualTo("APPLYING");
        assertThat(STUB.refund(refundNo)).isNotNull();
        assertThat(STUB.refund(refundNo).amountFen).isEqualTo(PACK_PRICE_FEN);

        HttpResponse<String> replay = postJson(
                port,
                "/api/payment/orders/" + orderNo + "/refunds",
                session.accessToken(),
                "{\"reason\":\"未使用\"}",
                headers);
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(json(replay.body()).get("refundNo").asText()).isEqualTo(refundNo);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refund_orders", Integer.class))
                .isEqualTo(1);

        // concurrent duplicate application under a different idempotency key reuses the APPLYING refund
        HttpResponse<String> parallel = postJson(
                port,
                "/api/payment/orders/" + orderNo + "/refunds",
                session.accessToken(),
                "{\"reason\":\"重复申请\"}",
                Map.of("Idempotency-Key", "refund-key-2"));
        assertThat(parallel.statusCode()).isEqualTo(201);
        assertThat(json(parallel.body()).get("refundNo").asText()).isEqualTo(refundNo);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refund_orders", Integer.class))
                .isEqualTo(1);

        STUB.completeRefund(refundNo);
        HttpResponse<String> callback = STUB.fireRefundSuccessCallback(port, orderNo, refundNo, platformPrivateKey);
        assertThat(callback.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT status FROM refund_orders WHERE refund_no = ?", String.class, refundNo))
                .isEqualTo("SUCCESS");
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("REFUNDED");
        assertThat(packBalance(session.userId())).isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT refunded_at IS NOT NULL AND remaining_micros = 0 AND refund_no = ? "
                                + "FROM credit_grants WHERE idempotency_key = ?",
                        Boolean.class,
                        refundNo,
                        "pay:" + orderNo))
                .isTrue();
        assertThat(packLedgerSum(session.userId())).isZero();
        assertThat(ledgerGroupsBalanced(session.userId())).isTrue();
        assertThat(jdbc.queryForObject(
                        "SELECT COALESCE(SUM(e.amount_micros), 0) FROM ledger_entries e "
                                + "JOIN ledger_accounts a ON a.id = e.account_id "
                                + "WHERE a.account_type = 'SYS_REFUND' AND e.refund_no = ?",
                        Long.class,
                        refundNo))
                .isEqualTo(PACK_INCLUDED_MICROS);

        // duplicate REFUND_SUCCESS callback (fresh notifyId) stays idempotent
        HttpResponse<String> duplicate = STUB.fireRefundSuccessCallback(port, orderNo, refundNo, platformPrivateKey);
        assertThat(duplicate.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ledger_entries WHERE refund_no = ?", Integer.class, refundNo))
                .isEqualTo(2);
        assertThat(packBalance(session.userId())).isZero();

        HttpResponse<String> second = postJson(
                port,
                "/api/payment/orders/" + orderNo + "/refunds",
                session.accessToken(),
                "{}",
                Map.of("Idempotency-Key", "refund-key-3"));
        assertThat(second.statusCode()).isEqualTo(409);
        assertThat(json(second.body()).get("error").get("code").asText()).isEqualTo("REFUND_NOT_ALLOWED");
    }

    @Test
    void partialRefundsClawBackProportionallyAndAccumulateToFull() throws Exception {
        Session session = register("pay-partial");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);
        String orderNo = createPaidOrder(session, packCode);
        assertThat(packBalance(session.userId())).isEqualTo(PACK_INCLUDED_MICROS);

        // First partial refund: 400 / 1000 fen -> 40% of the granted credits clawed back.
        HttpResponse<String> first = postJson(
                port,
                "/api/payment/orders/" + orderNo + "/refunds",
                session.accessToken(),
                "{\"reason\":\"部分退款\",\"amountFen\":400}",
                Map.of("Idempotency-Key", "partial-key-1"));
        assertThat(first.statusCode()).isEqualTo(201);
        String refundNo1 = json(first.body()).get("refundNo").asText();
        assertThat(json(first.body()).get("amountFen").asLong()).isEqualTo(400L);
        STUB.completeRefund(refundNo1);
        assertThat(STUB.fireRefundSuccessCallback(port, orderNo, refundNo1, platformPrivateKey)
                        .statusCode())
                .isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("PARTIAL_REFUNDED");
        assertThat(packBalance(session.userId())).isEqualTo(1_200_000L);
        assertThat(packLedgerSum(session.userId())).isEqualTo(1_200_000L);
        assertThat(ledgerGroupsBalanced(session.userId())).isTrue();
        // The grant is only marked refunded once the whole order amount has been refunded.
        assertThat(jdbc.queryForObject(
                        "SELECT refunded_at IS NULL FROM credit_grants WHERE idempotency_key = ?",
                        Boolean.class,
                        "pay:" + orderNo))
                .isTrue();

        // Over-refund beyond the remaining 600 fen is rejected without creating a refund.
        HttpResponse<String> tooMuch = postJson(
                port,
                "/api/payment/orders/" + orderNo + "/refunds",
                session.accessToken(),
                "{\"reason\":\"超额\",\"amountFen\":601}",
                Map.of("Idempotency-Key", "partial-key-too-much"));
        assertThat(tooMuch.statusCode()).isEqualTo(409);
        assertThat(json(tooMuch.body()).get("error").get("code").asText()).isEqualTo("REFUND_EXCEEDS_PAID_AMOUNT");

        // Second refund without amount takes the remaining 600 fen -> order becomes REFUNDED.
        HttpResponse<String> second = postJson(
                port,
                "/api/payment/orders/" + orderNo + "/refunds",
                session.accessToken(),
                "{\"reason\":\"退完剩余\"}",
                Map.of("Idempotency-Key", "partial-key-2"));
        assertThat(second.statusCode()).isEqualTo(201);
        String refundNo2 = json(second.body()).get("refundNo").asText();
        assertThat(json(second.body()).get("amountFen").asLong()).isEqualTo(600L);
        STUB.completeRefund(refundNo2);
        assertThat(STUB.fireRefundSuccessCallback(port, orderNo, refundNo2, platformPrivateKey)
                        .statusCode())
                .isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("REFUNDED");
        assertThat(packBalance(session.userId())).isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT refunded_at IS NOT NULL AND remaining_micros = 0 FROM credit_grants "
                                + "WHERE idempotency_key = ?",
                        Boolean.class,
                        "pay:" + orderNo))
                .isTrue();
        assertThat(ledgerGroupsBalanced(session.userId())).isTrue();
    }

    @Test
    void usedPackIsNotRefundableAndStuckApplyingRefundIsResolvedByQuery() throws Exception {
        Session session = register("pay-refund-2");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);

        // PAY-16: used credits -> rejected, wallet unchanged
        String usedOrder = createPaidOrder(session, packCode);
        String requestId = "bfreq_refundtest" + unique();
        transactionTemplate.executeWithoutResult(status -> {
            walletService.hold(
                    session.userId(), requestId, Micros.of(500), Instant.now().plusSeconds(600));
            walletService.settle(session.userId(), requestId, Micros.of(500));
        });
        long balanceAfterUse = packBalance(session.userId());
        assertThat(balanceAfterUse).isEqualTo(PACK_INCLUDED_MICROS - 500);
        HttpResponse<String> rejected = postJson(
                port,
                "/api/payment/orders/" + usedOrder + "/refunds",
                session.accessToken(),
                "{}",
                Map.of("Idempotency-Key", "used-refund"));
        assertThat(rejected.statusCode()).isEqualTo(409);
        assertThat(json(rejected.body()).get("error").get("code").asText())
                .isEqualTo("REFUND_NOT_ALLOWED_CREDITS_USED");
        assertThat(packBalance(session.userId())).isEqualTo(balanceAfterUse);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, usedOrder))
                .isEqualTo("PAID");

        // PAY-17: refund callback delayed -> repair job queries the channel and confirms once
        String orderNo = createPaidOrder(session, packCode);
        HttpResponse<String> applied = postJson(
                port,
                "/api/payment/orders/" + orderNo + "/refunds",
                session.accessToken(),
                "{}",
                Map.of("Idempotency-Key", "query-refund"));
        assertThat(applied.statusCode()).isEqualTo(201);
        String refundNo = json(applied.body()).get("refundNo").asText();
        STUB.completeRefund(refundNo);
        jdbc.update(
                "UPDATE refund_orders SET created_at = ? WHERE refund_no = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(120)),
                refundNo);
        assertThat(maintenanceService.repairApplyingRefunds()).isEqualTo(1);
        RefundOrderRow refund = refundOrderMapper.selectByRefundNo(refundNo);
        assertThat(refund.getStatus()).isEqualTo("SUCCESS");
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("REFUNDED");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ledger_entries WHERE refund_no = ?", Integer.class, refundNo))
                .isEqualTo(2);
        long packAfterBoth = packLedgerSum(session.userId());
        // late callback for the already-refunded order stays idempotent
        HttpResponse<String> late = STUB.fireRefundSuccessCallback(port, orderNo, refundNo, platformPrivateKey);
        assertThat(late.statusCode()).isEqualTo(200);
        assertThat(packLedgerSum(session.userId())).isEqualTo(packAfterBoth);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ledger_entries WHERE refund_no = ?", Integer.class, refundNo))
                .isEqualTo(2);
    }

    // ---------- PAY-18 ----------

    @Test
    void reconciliationRecordsLongShortAmountAndRefundDiffsWithoutSilentEdits() throws Exception {
        Session session = register("pay-recon");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);

        // long: channel paid, local still PAYING (callback lost) -> auto repaired + diff recorded
        String longOrder = createOrder(session, packCode, "k-" + unique());
        STUB.markPaid(longOrder);
        // short: local PAID but channel bill hides the trade
        String shortOrder = createPaidOrder(session, packCode);
        STUB.hideFromBill(shortOrder);
        // amount mismatch: extra bill row for the paid order with a different amount
        String mismatchOrder = createPaidOrder(session, packCode);
        STUB.addExtraBillTrade(mismatchOrder, 999L, "PAID");
        // unknown long: channel bill trade without a local order
        STUB.addExtraBillTrade("bfpay_unknown_channel", 500L, "PAID");
        // refund diff: channel bill contains a SUCCESS refund unknown locally
        STUB.addExtraBillRefund("brf_ghost", STUB.trade(mismatchOrder).tradeNo, 300L, "SUCCESS");

        long balanceBefore = packBalance(session.userId());
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        int created = reconciliationService.run(today);
        // PAY-16: the auto-repaired long order is history (RESOLVED), not a new OPEN diff.
        assertThat(created).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, longOrder))
                .isEqualTo("PAID");
        assertThat(packBalance(session.userId())).isEqualTo(balanceBefore + PACK_INCLUDED_MICROS);
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM payment_orders WHERE order_no = ?", String.class, shortOrder))
                .isEqualTo("PAID");

        List<String> types = jdbc.queryForList(
                "SELECT CONCAT(order_no, ':', type) FROM reconciliation_items WHERE kind = 'PAYMENT' ORDER BY id",
                String.class);
        assertThat(types)
                .contains(
                        longOrder + ":LONG_PAID_REPAIRED",
                        shortOrder + ":SHORT_LOCAL_PAID_NOT_IN_CHANNEL",
                        mismatchOrder + ":AMOUNT_MISMATCH",
                        "bfpay_unknown_channel:LONG_PAID_UNKNOWN_ORDER",
                        mismatchOrder + ":REFUND_DIFF_CHANNEL_ONLY");
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM reconciliation_items WHERE order_no = ? AND type = 'LONG_PAID_REPAIRED'",
                        String.class,
                        longOrder))
                .isEqualTo("RESOLVED");
        assertThat(jdbc.queryForList(
                        "SELECT status FROM reconciliation_items WHERE kind = 'PAYMENT' AND type <> 'LONG_PAID_REPAIRED'",
                        String.class))
                .containsOnly("OPEN");

        // rerun is idempotent and does not duplicate OPEN items; ledger stays balanced
        int rerun = reconciliationService.run(today);
        assertThat(rerun).isZero();
        assertThat(ledgerGroupsBalanced(session.userId())).isTrue();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM reconciliation_runs WHERE kind = 'PAYMENT' AND biz_date = ?",
                        Integer.class,
                        java.sql.Date.valueOf(today)))
                .isEqualTo(1);
    }

    // ---------- helpers ----------

    @Test
    void opsRefundRequiresReasonIsAuditedAndUsesSharedIdempotentFlow() throws Exception {
        Session reader = register("ops-refund");
        String packCode = createPack(PACK_PRICE_FEN, PACK_INCLUDED_MICROS);
        String orderNo = createPaidOrder(reader, packCode);
        long balanceBeforeRefund = packBalance(reader.userId());

        String opsEmail = uniqueEmail("ops-refund-ops");
        HttpResponse<String> reg = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + opsEmail + "\",\"password\":\"" + PASSWORD + "\"}");
        long opsId = json(reg.body()).get("user").get("id").asLong();
        userIds.add(opsId);
        jdbc.update("UPDATE users SET role = 'OPS' WHERE id = ?", opsId);
        HttpResponse<String> login = postJson(
                port, "/api/auth/login", null, "{\"email\":\"" + opsEmail + "\",\"password\":\"" + PASSWORD + "\"}");
        String opsToken = json(login.body()).get("accessToken").asText();
        String path = "/api/ops/orders/" + orderNo + "/refunds";

        HttpResponse<String> readerCall = postJson(
                port, path, reader.accessToken(), "{\"reason\":\"reader\"}", Map.of("Idempotency-Key", "rk-reader"));
        assertThat(readerCall.statusCode()).isEqualTo(403);
        HttpResponse<String> blankReason =
                postJson(port, path, opsToken, "{\"reason\":\"   \"}", Map.of("Idempotency-Key", "rk-blank"));
        assertThat(blankReason.statusCode()).isEqualTo(400);
        HttpResponse<String> noKey = postJson(port, path, opsToken, "{\"reason\":\"客服补偿退款\"}");
        assertThat(noKey.statusCode()).isEqualTo(400);
        HttpResponse<String> longReason = postJson(
                port,
                path,
                opsToken,
                "{\"reason\":\"" + "x".repeat(256) + "\"}",
                Map.of("Idempotency-Key", "rk-long-reason"));
        assertThat(longReason.statusCode()).isEqualTo(400);
        HttpResponse<String> longKey =
                postJson(port, path, opsToken, "{\"reason\":\"客服补偿退款\"}", Map.of("Idempotency-Key", "k".repeat(129)));
        assertThat(longKey.statusCode()).isEqualTo(400);

        HttpResponse<String> applied =
                postJson(port, path, opsToken, "{\"reason\":\"客服补偿退款\"}", Map.of("Idempotency-Key", "rk-ops-1"));
        assertThat(applied.statusCode()).isEqualTo(201);
        JsonNode refund = json(applied.body());
        String refundNo = refund.get("refundNo").asText();
        assertThat(refundNo).startsWith("brf_");
        assertThat(refund.get("status").asText()).isEqualTo("APPLYING");
        assertThat(jdbc.queryForObject("SELECT user_id FROM refund_orders WHERE refund_no = ?", Long.class, refundNo))
                .isEqualTo(reader.userId());
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'REFUND_APPLY_OPS' AND target_id = ? "
                                + "AND actor_id = ? AND CAST(after_json AS CHAR) LIKE '%SUCCESS%'",
                        Integer.class, orderNo, Long.toString(opsId)))
                .isEqualTo(1);

        // Replay with same key returns the same refund without a second channel refund.
        HttpResponse<String> replay =
                postJson(port, path, opsToken, "{\"reason\":\"客服补偿退款\"}", Map.of("Idempotency-Key", "rk-ops-1"));
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(json(replay.body()).get("refundNo").asText()).isEqualTo(refundNo);

        STUB.completeRefund(refundNo);
        HttpResponse<String> callback = STUB.fireRefundSuccessCallback(port, orderNo, refundNo, platformPrivateKey);
        assertThat(callback.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT status FROM refund_orders WHERE refund_no = ?", String.class, refundNo))
                .isEqualTo("SUCCESS");
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("REFUNDED");
        assertThat(packBalance(reader.userId())).isEqualTo(balanceBeforeRefund - PACK_INCLUDED_MICROS);
        assertThat(ledgerGroupsBalanced(reader.userId())).isTrue();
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

    private String createPack(long priceCents, long includedMicros) {
        String code = "tpack-" + UUID.randomUUID().toString().substring(0, 10);
        packCodes.add(code);
        CreditPackRow pack = new CreditPackRow();
        pack.setCode(code);
        pack.setName("测试额度包");
        pack.setPriceCents(priceCents);
        pack.setIncludedMicros(includedMicros);
        pack.setStatus("ACTIVE");
        pack.setCreatedAt(Instant.now());
        creditPackMapper.insert(pack);
        return code;
    }

    private String createPlan(String code, long priceCents, long includedMicros) {
        planCodes.add(code);
        PlanRow plan = new PlanRow();
        plan.setCode(code);
        plan.setName("测试套餐");
        plan.setPriceCents(priceCents);
        plan.setPeriodDays(30);
        plan.setIncludedMicros(includedMicros);
        plan.setMaxConcurrency(5);
        plan.setRpmLimit(60);
        plan.setTpmLimit(100000);
        plan.setStatus("ACTIVE");
        plan.setCreatedAt(Instant.now());
        planMapper.insert(plan);
        return code;
    }

    private String createOrder(Session session, String productCode, String idempotencyKey) throws Exception {
        HttpResponse<String> response = postJson(
                port,
                "/api/payment/orders",
                session.accessToken(),
                "{\"productCode\":\"" + productCode + "\"}",
                Map.of("Idempotency-Key", idempotencyKey));
        assertThat(response.statusCode()).isEqualTo(201);
        return json(response.body()).get("orderNo").asText();
    }

    private String createPaidOrder(Session session, String productCode) throws Exception {
        String orderNo = createOrder(session, productCode, "k-" + unique());
        STUB.markPaid(orderNo);
        HttpResponse<String> callback = STUB.fireTradePaidCallback(port, orderNo, platformPrivateKey);
        assertThat(callback.statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("PAID");
        return orderNo;
    }

    private void ageOrder(String orderNo, int secondsAgo) {
        jdbc.update(
                "UPDATE payment_orders SET created_at = ? WHERE order_no = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(secondsAgo)),
                orderNo);
    }

    private void expireOrder(String orderNo) {
        jdbc.update(
                "UPDATE payment_orders SET expire_at = ? WHERE order_no = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(5)),
                orderNo);
    }

    private long packBalance(long userId) {
        Long value =
                jdbc.queryForObject("SELECT pack_balance_micros FROM wallets WHERE user_id = ?", Long.class, userId);
        return value == null ? 0L : value;
    }

    private long packLedgerSum(long userId) {
        Long sum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(e.amount_micros), 0) FROM ledger_entries e "
                        + "JOIN ledger_accounts a ON a.id = e.account_id "
                        + "WHERE a.user_id = ? AND a.account_type = 'USER_PACK'",
                Long.class,
                userId);
        return sum == null ? 0L : sum;
    }

    private boolean ledgerGroupsBalanced(long userId) {
        List<Long> sums = jdbc.queryForList(
                "SELECT SUM(amount_micros) FROM ledger_entries WHERE entry_group IN ("
                        + "SELECT e.entry_group FROM ledger_entries e JOIN ledger_accounts a ON e.account_id = a.id "
                        + "WHERE a.user_id = ?) GROUP BY entry_group",
                Long.class,
                userId);
        return sums.stream().allMatch(sum -> sum != null && sum == 0L);
    }

    private static PrivateKey strangerKey() {
        try {
            java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair().getPrivate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String unique() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private record Session(long userId, String accessToken) {}
}
