package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.common.audit.AuditMapper;
import com.bookfriend.foundation.core.payment.InProcessPaymentChannelClient;
import com.bookfriend.foundation.core.payment.PaymentTestSupport;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderExceptions;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.callback.PaymentCallbackInboxWorker;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.PaymentStatus;
import com.bookfriend.foundation.payment.service.FulfillmentService;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import com.bookfriend.foundation.payment.service.PaymentService;
import com.bookfriend.foundation.wallet.persistence.PayLedgerMapper;
import com.bookfriend.foundation.wallet.persistence.TokenLedgerMapper;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class PurchaseFlowIT {

    static final String CALLBACK_SECRET = PaymentTestSupport.CALLBACK_SECRET;
    static final Path UPLOAD_DIR;
    static final Path ARCHIVE_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-uploads-");
            ARCHIVE_DIR = Files.createTempDirectory("bookfriend-archive-");
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestSupport.register(registry);
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("bookfriend.uploads.dir", UPLOAD_DIR::toString);
        registry.add("bookfriend.archive.dir", ARCHIVE_DIR::toString);
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ProductService products;

    @Autowired
    private FulfillmentService fulfillment;

    @Autowired
    private OrderService orders;

    @Autowired
    private PaymentService payments;

    @Autowired
    private InProcessPaymentChannelClient channel;

    @Autowired
    private PaymentCallbackInboxWorker inboxWorker;

    @Autowired
    private com.bookfriend.foundation.core.ops.ArchiveService archiveService;

    @Autowired
    private com.bookfriend.foundation.core.ops.DataRetentionJob retentionJob;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PayLedgerMapper payLedger;

    @Autowired
    private TokenLedgerMapper tokenLedger;

    @Autowired
    private AuditMapper audit;

    @Autowired
    private Clock clock;

    @AfterEach
    void resetChannel() {
        channel.reset();
    }

    @Test
    void purchaseLifecycle() throws Exception {
        String alice = register("alice");
        String bob = register("bob");
        Product pack = products.create("pack-1", "体验包", 1000, 100);

        String created = postJson("/api/orders", alice, "o-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(created, "$.id");
        assertEquals("PENDING_PAYMENT", JsonPath.read(created, "$.status"));

        String createdAgain = postJson("/api/orders", alice, "o-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        assertEquals(orderId, number(createdAgain, "$.id"));

        mvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + bob))
                .andExpect(status().isNotFound());

        String paid = postJson("/api/orders/" + orderId + "/payments", alice, "p-1", "");
        assertEquals("SUCCEEDED", JsonPath.read(paid, "$.status"));
        assertTrue(((String) JsonPath.read(paid, "$.channelPaymentNo")).startsWith("MPAY-"));
        assertEquals("PAID", JsonPath.read(paid, "$.channelStatus"));
        String paidAgain = postJson("/api/orders/" + orderId + "/payments", alice, "p-1", "");
        assertEquals((String) JsonPath.read(paid, "$.paymentNo"),
                (String) JsonPath.read(paidAgain, "$.paymentNo"));

        awaitFulfilled(alice, orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCredits").value(1000))
                .andExpect(jsonPath("$.lots[0].status").value("ACTIVE"));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());

        String refund = postJson("/api/orders/" + orderId + "/refunds", alice, "r-1",
                "{\"reason\":\"测试退款\"}");
        assertEquals("SUCCEEDED", JsonPath.read(refund, "$.status"));
        assertTrue(((String) JsonPath.read(refund, "$.channelRefundNo")).startsWith("MREF-"));
        String refundAgain = postJson("/api/orders/" + orderId + "/refunds", alice, "r-1",
                "{\"reason\":\"测试退款\"}");
        assertEquals((String) JsonPath.read(refund, "$.refundNo"),
                (String) JsonPath.read(refundAgain, "$.refundNo"));
        assertEquals("SUCCEEDED", JsonPath.read(refundAgain, "$.status"));

        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + alice))
                .andExpect(jsonPath("$.availableCredits").value(0))
                .andExpect(jsonPath("$.lots[0].status").value("REFUNDED"));
        String refundedDetail = mvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + alice))
                .andExpect(jsonPath("$.status").value("REFUNDED"))
                .andExpect(jsonPath("$.item.sku").value("pack-1"))
                .andExpect(jsonPath("$.snapshot.name").value("体验包"))
                .andExpect(jsonPath("$.payments.length()").value(1))
                .andExpect(jsonPath("$.payments[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.refunds.length()").value(1))
                .andExpect(jsonPath("$.refunds[0].status").value("SUCCEEDED"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(1, ((List<Object>) JsonPath.read(refundedDetail,
                "$.timeline[?(@.status == 'PAID')]")).size());
        assertEquals(1, ((List<Object>) JsonPath.read(refundedDetail,
                "$.timeline[?(@.status == 'FULFILLED')]")).size());
        assertEquals(1, ((List<Object>) JsonPath.read(refundedDetail,
                "$.timeline[?(@.status == 'REFUNDED')]")).size());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
        assertTrue(audit.countByAction("ORDER_PAY") >= 1);
        assertTrue(audit.countByAction("ORDER_REFUND") >= 1);

        postJsonExpect("/api/orders/" + orderId + "/refunds", alice, "r-2",
                "{\"reason\":\"again\"}", 409);

        String second = postJson("/api/orders", alice, "o-2",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long secondId = number(second, "$.id");
        assertTrue(orders.closeExpired(0, 100) >= 1);
        mvc.perform(get("/api/orders/" + secondId).header("Authorization", "Bearer " + alice))
                .andExpect(jsonPath("$.status").value("CLOSED"));
        postJsonExpect("/api/orders/" + secondId + "/payments", alice, "p-3", "", 409);
        assertNotEquals(orderId, secondId);
    }

    @Test
    void orderListDetailCancelAndAdminQuery() throws Exception {
        String user = register("orderuser");
        String other = register("orderbob");
        register("orderadmin");
        jdbc.update("UPDATE acct_users SET role = 'ADMIN' WHERE username = 'orderadmin'");
        String admin = login("orderadmin");

        Product pack = products.create("order-pack", "订单包", 500, 50);
        String first = postJson("/api/orders", user, "list-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":2}");
        long firstId = number(first, "$.id");
        String orderNo = JsonPath.read(first, "$.orderNo");
        String second = postJson("/api/orders", user, "list-2",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long secondId = number(second, "$.id");

        mvc.perform(get("/api/orders?page=0&size=1").header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.hasNext").value(true));
        mvc.perform(get("/api/orders?status=PENDING_PAYMENT&page=0&size=10")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2));
        mvc.perform(get("/api/orders?createdFrom=2100-01-01T00:00:00")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/orders?status=NOT_A_STATUS")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/orders?createdFrom=bad-time")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/orders/" + firstId + "/cancel")
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/orders/" + firstId + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        mvc.perform(post("/api/orders/" + firstId + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        postJsonExpect("/api/orders/" + firstId + "/payments", user, "pay-closed", "", 409);

        String canceledDetail = mvc.perform(get("/api/orders/" + firstId)
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.item.sku").value("order-pack"))
                .andExpect(jsonPath("$.item.quantity").value(2))
                .andExpect(jsonPath("$.snapshot.tokenAmount").value(500))
                .andExpect(jsonPath("$.payments.length()").value(0))
                .andExpect(jsonPath("$.refunds.length()").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(1, ((List<Object>) JsonPath.read(canceledDetail,
                "$.timeline[?(@.status == 'CLOSED')]")).size());
        mvc.perform(get("/api/orders?status=CLOSED").header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));

        postJson("/api/orders/" + secondId + "/payments", user, "pay-live", "");
        mvc.perform(post("/api/orders/" + secondId + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isConflict());

        mvc.perform(get("/api/admin/orders?orderNo=" + orderNo)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].orderNo").value(orderNo))
                .andExpect(jsonPath("$.items[0].userId").isNumber());
        mvc.perform(get("/api/admin/orders/" + firstId)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderNo").value(orderNo));
        mvc.perform(get("/api/admin/orders")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isForbidden());
    }

    @Test
    void cancelAndPayRaceHasSingleWinner() throws Exception {
        String user = register("raceuser");
        long userId = jdbc.queryForObject(
                "SELECT id FROM acct_users WHERE username = ?", Long.class, "raceuser");
        Product pack = products.create("race-pack", "竞态包", 100, 10);
        for (int index = 0; index < 8; index++) {
            String created = postJson("/api/orders", user, "race-" + index,
                    "{\"productId\":" + pack.id() + ",\"quantity\":1}");
            long orderId = number(created, "$.id");
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            AtomicBoolean cancelWon = new AtomicBoolean(false);
            AtomicBoolean payWon = new AtomicBoolean(false);
            List<Exception> unexpected = Collections.synchronizedList(new ArrayList<>());
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    orders.cancel(userId, orderId);
                    cancelWon.set(true);
                } catch (OrderExceptions.OrderStateConflictException expected) {
                } catch (Exception error) {
                    unexpected.add(error);
                }
            });
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    payments.pay(userId, orderId, "race-pay-" + orderId);
                    payWon.set(true);
                } catch (PaymentExceptions.PaymentConflictException expected) {
                } catch (Exception error) {
                    unexpected.add(error);
                }
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
            assertTrue(unexpected.isEmpty(), () -> "unexpected errors: " + unexpected);
            assertTrue(cancelWon.get() ^ payWon.get(),
                    "exactly one of cancel/pay should win for order " + orderId);
            Order finalOrder = orders.get(orderId);
            long paymentsForOrder = PaymentTestSupport.scalar(jdbc,
                    "SELECT COUNT(*) FROM pay_payments WHERE order_id = ?", orderId);
            assertTrue(paymentsForOrder <= 1L);
            long refundsForOrder = PaymentTestSupport.scalar(jdbc,
                    "SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?", orderId);
            assertEquals(0L, PaymentTestSupport.scalar(jdbc, """
                    SELECT COUNT(*) FROM pay_payments
                    WHERE order_id = ? AND status IN ('INITIATED','PAYING')
                    """, orderId));
            assertEquals(0L, refundsForOrder);
            if (cancelWon.get()) {
                assertEquals(OrderStatus.CLOSED, finalOrder.status());
                assertEquals(0L, PaymentTestSupport.scalar(jdbc, """
                        SELECT COUNT(*) FROM pay_payments
                        WHERE order_id = ? AND status = 'SUCCEEDED'
                        """, orderId));
                assertEquals(0L, PaymentTestSupport.scalar(jdbc, """
                        SELECT COUNT(*) FROM pay_payments
                        WHERE order_id = ? AND status IN ('INITIATED','PAYING')
                        """, orderId));
                assertThrows(PaymentExceptions.PaymentConflictException.class,
                        () -> payments.pay(userId, orderId, "race-pay-" + orderId));
            } else {
                assertEquals(1L, paymentsForOrder);
                Payment paid = payments.listByOrder(userId, orderId).get(0);
                PaymentTestSupport.awaitPaymentStatus(jdbc, paid.paymentNo(), "SUCCEEDED");
                PaymentTestSupport.await("order paid after pay won " + orderId,
                        () -> orders.get(orderId).status() == OrderStatus.PAID
                                || orders.get(orderId).status() == OrderStatus.FULFILLED);
                Order settledOrder = orders.get(orderId);
                assertTrue(settledOrder.status() == OrderStatus.PAID
                        || settledOrder.status() == OrderStatus.FULFILLED);
                Payment settled = payments.get(paid.paymentNo());
                assertEquals(PaymentStatus.SUCCEEDED, settled.status());
                assertEquals(0L, settled.refundedCents());
                assertThrows(OrderExceptions.OrderStateConflictException.class,
                        () -> orders.cancel(userId, orderId));
            }
        }
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void asyncPaymentIntentConfirmCallbackAndAdminQuery() throws Exception {
        String user = register("payuser");
        String other = register("payother");
        register("payadmin");
        jdbc.update("UPDATE acct_users SET role = 'ADMIN' WHERE username = 'payadmin'");
        String admin = login("payadmin");
        Product pack = products.create("async-pack", "异步支付包", 700, 70);

        String orderJson = postJson("/api/orders", user, "async-order-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(orderJson, "$.id");
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "async-intent-1", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        assertEquals("INITIATED", JsonPath.read(intent, "$.status"));
        String channelPaymentNo = JsonPath.read(intent, "$.channelPaymentNo");
        assertTrue(channelPaymentNo.startsWith("MPAY-"));
        assertTrue(((String) JsonPath.read(intent, "$.channelPayUrl")).contains("/mockpay/cashier/"));
        assertEquals("INITIATED", JsonPath.read(intent, "$.channelStatus"));
        String intentAgain = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "async-intent-1", "");
        assertEquals(paymentNo, JsonPath.read(intentAgain, "$.paymentNo"));
        assertEquals(channelPaymentNo, JsonPath.read(intentAgain, "$.channelPaymentNo"));
        mvc.perform(post("/api/orders/" + orderId + "/payment-intents")
                        .header("Authorization", "Bearer " + user)
                        .header("Idempotency-Key", "async-intent-other"))
                .andExpect(status().isConflict());

        mvc.perform(get("/api/payments/" + paymentNo).header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INITIATED"))
                .andExpect(jsonPath("$.channelPaymentNo").value(channelPaymentNo));
        mvc.perform(get("/api/payments/" + paymentNo).header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/orders/" + orderId + "/payments")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/api/orders/" + orderId + "/payments")
                        .header("Authorization", "Bearer " + other))
                .andExpect(status().isNotFound());

        String confirmed = mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.channelStatus").value("PAID"))
                .andExpect(jsonPath("$.channelPaymentNo").value(channelPaymentNo))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String externalTxnId = JsonPath.read(confirmed, "$.externalTxnId");
        assertTrue(externalTxnId.startsWith("MPTXN-"));
        assertEquals(externalTxnId,
                channel.channelPaymentFor(paymentNo).externalTxnId());
        mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        awaitFulfilled(user, orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCredits").value(700));

        byte[] deliveredPayload = channel.lastCallbackPayload(paymentNo);
        String duplicateBody = new String(deliveredPayload, StandardCharsets.UTF_8);
        PaymentTestSupport.callback(mvc, duplicateBody, PaymentTestSupport.newNonce(),
                        CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.status").value("PROCESSED"));
        PaymentTestSupport.callback(mvc, duplicateBody, PaymentTestSupport.newNonce(),
                        CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));
        String tamperedBody = new String(channel.buildCallbackPayload(paymentNo, externalTxnId,
                700, "SUCCESS", "tampered"), StandardCharsets.UTF_8);
        PaymentTestSupport.callback(mvc, tamperedBody, PaymentTestSupport.newNonce(),
                        CALLBACK_SECRET)
                .andExpect(status().isConflict());
        assertEquals(1L, PaymentTestSupport.scalar(jdbc,
                "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?", paymentNo));
        assertEquals(1L, PaymentTestSupport.scalar(jdbc,
                "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ? AND status = 'PROCESSED'",
                paymentNo));
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(700));

        mvc.perform(get("/api/admin/payments?orderId=" + orderId)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].paymentNo").value(paymentNo))
                .andExpect(jsonPath("$.items[0].channelPaymentNo").value(channelPaymentNo));
        mvc.perform(get("/api/admin/payments/" + paymentNo)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentNo").value(paymentNo))
                .andExpect(jsonPath("$.channelStatus").value("PAID"));
        mvc.perform(get("/api/admin/payments").header("Authorization", "Bearer " + user))
                .andExpect(status().isForbidden());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void signedCallbackValidationFailureAndRetry() throws Exception {
        String user = register("cbuser");
        Product pack = products.create("cb-pack", "回调包", 70, 70);
        String orderJson = postJson("/api/orders", user, "cb-order-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(orderJson, "$.id");
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "cb-intent-1", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        String failExternal = "MOCK-FAIL-" + UUID.randomUUID();
        String failBody = new String(channel.buildCallbackPayload(paymentNo, failExternal, 70,
                "FAILED", "CARD_DECLINED"), StandardCharsets.UTF_8);

        PaymentTestSupport.callback(mvc, failBody, PaymentTestSupport.newNonce(), "wrong-secret")
                .andExpect(status().isUnauthorized());
        PaymentTestSupport.callbackWithoutHeaders(mvc, failBody)
                .andExpect(status().isUnauthorized());
        PaymentTestSupport.callback(mvc, failBody, PaymentTestSupport.newNonce(),
                        CALLBACK_SECRET, Instant.now().getEpochSecond() - 3600)
                .andExpect(status().isUnauthorized());
        String invalidPayload = PaymentTestSupport.callbackBody(paymentNo,
                "MOCK-BAD-" + UUID.randomUUID(), 70, "PENDING", null);
        String invalidNonce = PaymentTestSupport.newNonce();
        PaymentTestSupport.callback(mvc, invalidPayload, invalidNonce, CALLBACK_SECRET)
                .andExpect(status().isBadRequest());
        PaymentTestSupport.callback(mvc, invalidPayload, invalidNonce, CALLBACK_SECRET)
                .andExpect(status().isUnauthorized());

        String failNonce = "nonce-0123456789abcdef";
        PaymentTestSupport.callback(mvc, failBody, failNonce, CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.status").value("RECEIVED"));
        PaymentTestSupport.awaitInbox("failed payment callback processed", inboxWorker,
                () -> "PROCESSED".equals(PaymentTestSupport.inboxStatus(jdbc, paymentNo,
                        failExternal))
                        && "FAILED".equals(PaymentTestSupport.paymentStatus(jdbc, paymentNo)));
        PaymentTestSupport.callback(mvc, failBody, failNonce, CALLBACK_SECRET)
                .andExpect(status().isUnauthorized());
        PaymentTestSupport.callback(mvc, failBody, PaymentTestSupport.newNonce(),
                        CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));
        mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isConflict());

        String intent2 = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "cb-intent-2", "");
        String paymentNo2 = JsonPath.read(intent2, "$.paymentNo");
        String wrongExternal = "MOCK-WRONG-" + UUID.randomUUID();
        String wrongAmount = new String(channel.buildCallbackPayload(paymentNo2, wrongExternal,
                71, "SUCCESS", null), StandardCharsets.UTF_8);
        String wrongNonce = PaymentTestSupport.newNonce();
        PaymentTestSupport.callback(mvc, wrongAmount, wrongNonce, CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true));
        PaymentTestSupport.awaitInbox("wrong amount callback dead", inboxWorker,
                () -> "DEAD".equals(PaymentTestSupport.inboxStatus(jdbc, paymentNo2,
                        wrongExternal)));
        assertEquals("INITIATED", PaymentTestSupport.paymentStatus(jdbc, paymentNo2));
        assertEquals(1L, PaymentTestSupport.scalar(jdbc, """
                SELECT COUNT(*) FROM pay_callbacks
                WHERE payment_no = ? AND status = 'DEAD' AND last_error IS NOT NULL
                  AND attempt_count >= 2
                """, paymentNo2));
        PaymentTestSupport.callback(mvc, wrongAmount, wrongNonce, CALLBACK_SECRET)
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/payments/" + paymentNo2).header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INITIATED"));

        String successExternal = "MOCK-TXN-" + UUID.randomUUID();
        channel.simulatePaymentSuccess(paymentNo2, successExternal);
        PaymentTestSupport.awaitInbox("success callback processed after dead one", inboxWorker,
                () -> "PROCESSED".equals(PaymentTestSupport.inboxStatus(jdbc, paymentNo2,
                        successExternal))
                        && "SUCCEEDED".equals(PaymentTestSupport.paymentStatus(jdbc, paymentNo2)));
        byte[] successPayload = channel.lastCallbackPayload(paymentNo2);
        PaymentTestSupport.callback(mvc, new String(successPayload, StandardCharsets.UTF_8),
                        PaymentTestSupport.newNonce(), CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));
        awaitFulfilled(user, orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(70));
        assertEquals(2L, PaymentTestSupport.scalar(jdbc,
                "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?", paymentNo2));
        assertEquals(1L, PaymentTestSupport.scalar(jdbc, """
                SELECT COUNT(*) FROM pay_callbacks
                WHERE payment_no = ? AND status = 'PROCESSED'
                """, paymentNo2));

        String orderJson2 = postJson("/api/orders", user, "cb-order-2",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId2 = number(orderJson2, "$.id");
        String intent3 = postJson("/api/orders/" + orderId2 + "/payment-intents", user,
                "cb-intent-3", "");
        String paymentNo3 = JsonPath.read(intent3, "$.paymentNo");
        Thread.sleep(20);
        assertTrue(payments.closeStalePayments(0) >= 1);
        assertEquals(PaymentStatus.EXPIRED, payments.get(paymentNo3).status());
        String expiredExternal = "MOCK-TXN-" + UUID.randomUUID();
        channel.simulatePaymentSuccess(paymentNo3, expiredExternal);
        PaymentTestSupport.awaitInbox("expired payment late success processed", inboxWorker,
                () -> "PROCESSED".equals(PaymentTestSupport.inboxStatus(jdbc, paymentNo3,
                        expiredExternal))
                        && "SUCCEEDED".equals(PaymentTestSupport.paymentStatus(jdbc, paymentNo3)));
        assertEquals(OrderStatus.PAID, orders.get(orderId2).status());

        String orderJson3 = postJson("/api/orders", user, "cb-order-3",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId3 = number(orderJson3, "$.id");
        String intent4 = postJson("/api/orders/" + orderId3 + "/payment-intents", user,
                "cb-intent-4", "");
        String paymentNo4 = JsonPath.read(intent4, "$.paymentNo");
        String crossPayment = new String(channel.buildCallbackPayload(paymentNo4,
                successExternal, 70, "FAILED", "duplicate"), StandardCharsets.UTF_8);
        PaymentTestSupport.callback(mvc, crossPayment, PaymentTestSupport.newNonce(),
                        CALLBACK_SECRET)
                .andExpect(status().isConflict());
        assertEquals("INITIATED", PaymentTestSupport.paymentStatus(jdbc, paymentNo4));
        assertEquals(OrderStatus.PENDING_PAYMENT, orders.get(orderId3).status());
        assertEquals(0L, PaymentTestSupport.scalar(jdbc,
                "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?", paymentNo4));
    }

    @Test
    void lateCallbackAfterCancelIsAutoRefunded() throws Exception {
        String user = register("lateuser");
        Product pack = products.create("late-pack", "延迟包", 120, 90);
        String orderJson = postJson("/api/orders", user, "late-order-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(orderJson, "$.id");
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "late-intent-1", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        mvc.perform(post("/api/orders/" + orderId + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        assertEquals(PaymentStatus.CLOSED, payments.get(paymentNo).status());
        mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isConflict());
        postJsonExpect("/api/orders/" + orderId + "/payments", user, "late-pay-1", "", 409);
        assertEquals(PaymentStatus.CLOSED, payments.get(paymentNo).status());

        channel.simulatePaymentSuccess(paymentNo, "MOCK-LATE-" + UUID.randomUUID());
        String refundNo = awaitLateRefund(orderId, paymentNo, 90L);
        byte[] latePayload = channel.lastCallbackPayload(paymentNo);
        PaymentTestSupport.callback(mvc, new String(latePayload, StandardCharsets.UTF_8),
                        PaymentTestSupport.newNonce(), CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(true));
        assertEquals(1L, PaymentTestSupport.scalar(jdbc,
                "SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?", orderId));
        assertEquals(90L, PaymentTestSupport.scalar(jdbc,
                "SELECT refunded_cents FROM pay_payments WHERE payment_no = ?", paymentNo));

        mvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.payments.length()").value(1))
                .andExpect(jsonPath("$.payments[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.payments[0].refundedCents").value(90))
                .andExpect(jsonPath("$.refunds.length()").value(1))
                .andExpect(jsonPath("$.refunds[0].refundNo").value(refundNo))
                .andExpect(jsonPath("$.refunds[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.refunds[0].channelRefundNo").isNotEmpty())
                .andExpect(jsonPath("$.refunds[0].channelStatus").value("SUCCEEDED"));
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCredits").value(0));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());

        String orderJson2 = postJson("/api/orders", user, "late-order-2",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId2 = number(orderJson2, "$.id");
        String intent2 = postJson("/api/orders/" + orderId2 + "/payment-intents", user,
                "late-intent-2", "");
        String paymentNo2 = JsonPath.read(intent2, "$.paymentNo");
        mvc.perform(post("/api/orders/" + orderId2 + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk());
        assertEquals(PaymentStatus.CLOSED, payments.get(paymentNo2).status());
        channel.simulatePaymentSuccess(paymentNo2, "MOCK-CLOSED-" + UUID.randomUUID());
        awaitLateRefund(orderId2, paymentNo2, 90L);
        assertEquals(OrderStatus.CLOSED, orders.get(orderId2).status());
        assertEquals("SUCCEEDED", PaymentTestSupport.refundStatus(jdbc, awaitRefundNo(orderId2)));

        String orderJson3 = postJson("/api/orders", user, "late-order-3",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId3 = number(orderJson3, "$.id");
        String intent3 = postJson("/api/orders/" + orderId3 + "/payment-intents", user,
                "late-intent-3", "");
        String paymentNo3 = JsonPath.read(intent3, "$.paymentNo");
        jdbc.update("UPDATE pay_payments SET created_at = ? WHERE payment_no = ?",
                LocalDateTime.now(clock).minusMinutes(30), paymentNo3);
        payments.closeStalePayments(15);
        assertEquals(PaymentStatus.EXPIRED, payments.get(paymentNo3).status());
        mvc.perform(post("/api/orders/" + orderId3 + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        assertEquals(PaymentStatus.EXPIRED, payments.get(paymentNo3).status());
        channel.simulatePaymentSuccess(paymentNo3, "MOCK-EXPIRED-" + UUID.randomUUID());
        awaitLateRefund(orderId3, paymentNo3, 90L);
        assertEquals(OrderStatus.CLOSED, orders.get(orderId3).status());
        assertEquals("SUCCEEDED", PaymentTestSupport.refundStatus(jdbc, awaitRefundNo(orderId3)));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void delayedCallbackKeepsPaymentPayingUntilInboxWorkerSettles() throws Exception {
        String user = register("delayuser");
        Product pack = products.create("delay-pack", "延迟回调包", 300, 30);
        String created = postJson("/api/orders", user, "delay-order-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(created, "$.id");
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "delay-intent-1", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");

        channel.setPaymentCallbacksEnabled(false);
        String pendingConfirm;
        try {
            pendingConfirm = mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                            .header("Authorization", "Bearer " + user))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("PAYING"))
                    .andExpect(jsonPath("$.channelStatus").value("PAID"))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertNull(JsonPath.read(pendingConfirm, "$.externalTxnId"));
            assertEquals(OrderStatus.PENDING_PAYMENT, orders.get(orderId).status());
            assertEquals(0L, PaymentTestSupport.scalar(jdbc,
                    "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?", paymentNo));
            mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                    .andExpect(jsonPath("$.availableCredits").value(0));
            assertTrue(channel.deliverPendingPaymentCallback(paymentNo));
        } finally {
            channel.setPaymentCallbacksEnabled(true);
        }
        PaymentTestSupport.awaitPaymentStatus(jdbc, paymentNo, "SUCCEEDED");
        awaitFulfilled(user, orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(300));
        assertEquals("PROCESSED", PaymentTestSupport.inboxStatus(jdbc, paymentNo,
                JsonPath.read(pendingConfirm, "$.externalTxnId") == null
                        ? channel.channelPaymentFor(paymentNo).externalTxnId()
                        : JsonPath.read(pendingConfirm, "$.externalTxnId")));
        byte[] delivered = channel.lastCallbackPayload(paymentNo);
        PaymentTestSupport.callback(mvc, new String(delivered, StandardCharsets.UTF_8),
                        PaymentTestSupport.newNonce(), CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));
        assertEquals(1L, PaymentTestSupport.scalar(jdbc,
                "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?", paymentNo));
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(300));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void cancelIsRejectedWhileConfirmInFlightAndCancelClosesActiveIntent() throws Exception {
        String user = register("cancelguard");
        Product pack = products.create("cancel-guard-pack", "取消守卫包", 200, 20);
        String created = postJson("/api/orders", user, "cg-order-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(created, "$.id");
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "cg-intent-1", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");

        channel.setPaymentCallbacksEnabled(false);
        try {
            mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                            .header("Authorization", "Bearer " + user))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("PAYING"));
            mvc.perform(post("/api/orders/" + orderId + "/cancel")
                            .header("Authorization", "Bearer " + user))
                    .andExpect(status().isConflict());
            assertEquals(OrderStatus.PENDING_PAYMENT, orders.get(orderId).status());
            assertEquals(PaymentStatus.PAYING, payments.get(paymentNo).status());
            assertTrue(channel.deliverPendingPaymentCallback(paymentNo));
        } finally {
            channel.setPaymentCallbacksEnabled(true);
        }
        PaymentTestSupport.awaitPaymentStatus(jdbc, paymentNo, "SUCCEEDED");
        awaitFulfilled(user, orderId);
        assertEquals(OrderStatus.FULFILLED, orders.get(orderId).status());
        mvc.perform(post("/api/orders/" + orderId + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isConflict());

        String created2 = postJson("/api/orders", user, "cg-order-2",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId2 = number(created2, "$.id");
        String intent2 = postJson("/api/orders/" + orderId2 + "/payment-intents", user,
                "cg-intent-2", "");
        String paymentNo2 = JsonPath.read(intent2, "$.paymentNo");
        mvc.perform(post("/api/orders/" + orderId2 + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        assertEquals(PaymentStatus.CLOSED, payments.get(paymentNo2).status());
        mvc.perform(post("/api/payments/" + paymentNo2 + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isConflict());
        postJsonExpect("/api/orders/" + orderId2 + "/payments", user, "cg-pay-2", "", 409);
        assertEquals(PaymentStatus.CLOSED, payments.get(paymentNo2).status());
        assertEquals(OrderStatus.CLOSED, orders.get(orderId2).status());

        channel.simulatePaymentSuccess(paymentNo2, "MOCK-CANCEL-LATE-" + UUID.randomUUID());
        awaitLateRefund(orderId2, paymentNo2, 20L);
        assertEquals(PaymentStatus.SUCCEEDED, payments.get(paymentNo2).status());
        assertEquals(20L, payments.get(paymentNo2).refundedCents());
        assertEquals(OrderStatus.CLOSED, orders.get(orderId2).status());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void channelSyncRevertsPayingToInitiatedSoCancelCanSucceed() throws Exception {
        String user = register("syncrevertuser");
        Product pack = products.create("syncrevert-pack", "同步回退包", 150, 15);
        String created = postJson("/api/orders", user, "sr-order-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(created, "$.id");
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "sr-intent-1", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");

        channel.setChannelUnavailable(true);
        try {
            mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                            .header("Authorization", "Bearer " + user))
                    .andExpect(status().isServiceUnavailable());
            assertEquals(PaymentStatus.PAYING, payments.get(paymentNo).status());
            mvc.perform(post("/api/orders/" + orderId + "/cancel")
                            .header("Authorization", "Bearer " + user))
                    .andExpect(status().isConflict());
        } finally {
            channel.setChannelUnavailable(false);
        }

        Payment synced = payments.syncFromChannel(paymentNo);
        assertEquals(PaymentStatus.INITIATED, synced.status());
        mvc.perform(post("/api/orders/" + orderId + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        assertEquals(PaymentStatus.CLOSED, payments.get(paymentNo).status());

        channel.simulatePaymentSuccess(paymentNo, "MOCK-SYNC-LATE-" + UUID.randomUUID());
        awaitLateRefund(orderId, paymentNo, 15L);
        assertEquals(OrderStatus.CLOSED, orders.get(orderId).status());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void orderTimeoutWaitsForInFlightPaymentAndClosesUnstartedIntents() throws Exception {
        String user = register("timeoutguard");
        Product pack = products.create("timeout-guard-pack", "超时守卫包", 100, 10);
        String created = postJson("/api/orders", user, "tg-order-a",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long inFlightOrderId = number(created, "$.id");
        String intent = postJson("/api/orders/" + inFlightOrderId + "/payment-intents", user,
                "tg-intent-a", "");
        String inFlightPaymentNo = JsonPath.read(intent, "$.paymentNo");

        channel.setPaymentCallbacksEnabled(false);
        try {
            mvc.perform(post("/api/payments/" + inFlightPaymentNo + "/mock-confirm")
                            .header("Authorization", "Bearer " + user))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("PAYING"));
            jdbc.update("UPDATE ord_orders SET expires_at = ? WHERE id = ?",
                    LocalDateTime.now(clock).minusSeconds(1), inFlightOrderId);
            orders.closeExpired(0, 100);
            assertEquals(OrderStatus.PENDING_PAYMENT, orders.get(inFlightOrderId).status());
            assertEquals(PaymentStatus.PAYING, payments.get(inFlightPaymentNo).status());
            assertTrue(channel.deliverPendingPaymentCallback(inFlightPaymentNo));
        } finally {
            channel.setPaymentCallbacksEnabled(true);
        }
        PaymentTestSupport.awaitPaymentStatus(jdbc, inFlightPaymentNo, "SUCCEEDED");
        awaitFulfilled(user, inFlightOrderId);
        assertEquals(OrderStatus.FULFILLED, orders.get(inFlightOrderId).status());

        String created2 = postJson("/api/orders", user, "tg-order-b",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long unstartedOrderId = number(created2, "$.id");
        String intent2 = postJson("/api/orders/" + unstartedOrderId + "/payment-intents", user,
                "tg-intent-b", "");
        String unstartedPaymentNo = JsonPath.read(intent2, "$.paymentNo");
        jdbc.update("UPDATE ord_orders SET expires_at = ? WHERE id = ?",
                LocalDateTime.now(clock).minusSeconds(1), unstartedOrderId);
        assertTrue(orders.closeExpired(0, 100) >= 1);
        assertEquals(OrderStatus.CLOSED, orders.get(unstartedOrderId).status());
        assertEquals(PaymentStatus.CLOSED, payments.get(unstartedPaymentNo).status());
        mvc.perform(post("/api/payments/" + unstartedPaymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isConflict());
        postJsonExpect("/api/orders/" + unstartedOrderId + "/payments", user, "tg-pay-b", "",
                409);
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void activePaymentUniqueConstraintAndRequestBinding() throws Exception {
        String user = register("activebinduser");
        Product pack = products.create("active-bind-pack", "绑定测试", 100, 50);
        String orderJson = postJson("/api/orders", user, "active-bind-order",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(orderJson, "$.id");
        postJsonExpect("/api/orders", user, "active-bind-order",
                "{\"productId\":" + pack.id() + ",\"quantity\":2}", 409);
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "active-bind-intent", "");
        assertEquals("INITIATED", JsonPath.read(intent, "$.status"));
        postJsonExpect("/api/orders/" + orderId + "/payments", user, "active-bind-intent", "", 409);
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO pay_payments
                    (payment_no, order_id, user_id, amount_cents, channel, status,
                     idempotency_key, request_hash, version, created_at, updated_at)
                VALUES (?, ?, (SELECT id FROM acct_users WHERE username = ?), 50, 'MOCK',
                        'INITIATED', 'active-bind-other', NULL, 0, NOW(3), NOW(3))
                """, "PAY-DUP-" + UUID.randomUUID(), orderId, "activebinduser"));
    }

    @Test
    void concurrentCallbacksSettleOnce() throws Exception {
        String user = register("cbraceuser");
        Product pack = products.create("cbrace-pack", "并发回调包", 100, 100);
        String created = postJson("/api/orders", user, "cbrace-order-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(created, "$.id");
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "cbrace-intent-1", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        String externalTxnId = "MOCK-CONC-" + paymentNo;
        String body = new String(channel.buildCallbackPayload(paymentNo, externalTxnId, 100,
                "SUCCESS", null), StandardCharsets.UTF_8);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Exception> unexpected = Collections.synchronizedList(new ArrayList<>());
        List<String> responses = Collections.synchronizedList(new ArrayList<>());
        List<Future<?>> futures = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    String response = PaymentTestSupport.callback(mvc, body,
                                    PaymentTestSupport.newNonce(), CALLBACK_SECRET)
                            .andExpect(status().isOk())
                            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                    responses.add(response);
                } catch (Exception error) {
                    unexpected.add(error);
                }
            }));
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();
        for (Future<?> future : futures) {
            future.get(30, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        assertTrue(unexpected.isEmpty(), () -> "unexpected callback errors: " + unexpected);
        assertEquals(4, responses.size());
        long accepted = responses.stream()
                .filter(response -> Boolean.TRUE.equals(JsonPath.read(response, "$.accepted")))
                .count();
        long duplicates = responses.stream()
                .filter(response -> Boolean.TRUE.equals(JsonPath.read(response, "$.duplicate")))
                .count();
        assertTrue(accepted >= 1);
        assertTrue(duplicates >= 1);
        PaymentTestSupport.awaitInbox("concurrent callbacks settled once", inboxWorker,
                () -> "PROCESSED".equals(PaymentTestSupport.inboxStatus(jdbc, paymentNo,
                        externalTxnId))
                        && "SUCCEEDED".equals(PaymentTestSupport.paymentStatus(jdbc, paymentNo)));
        assertEquals("SUCCEEDED", payments.get(paymentNo).status().name());
        awaitFulfilled(user, orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCredits").value(100));
        assertEquals(1L, PaymentTestSupport.scalar(jdbc,
                "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?", paymentNo));
        assertEquals(1L, PaymentTestSupport.scalar(jdbc, """
                SELECT COUNT(*) FROM pay_callbacks
                WHERE payment_no = ? AND status = 'PROCESSED' AND attempt_count = 1
                """, paymentNo));
        assertEquals(1L, PaymentTestSupport.scalar(jdbc, """
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'payment.succeeded' AND payload_json LIKE ?
                """, "%" + paymentNo + "%"));
        assertEquals(1L, PaymentTestSupport.scalar(jdbc, """
                SELECT COUNT(*) FROM common_audit
                WHERE action = 'ORDER_PAY' AND target_id = ?
                """, orderId));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void adminPricingUsageAndRefundQueries() throws Exception {
        String user = register("adminquser");
        register("adminqadmin");
        jdbc.update("UPDATE acct_users SET role = 'ADMIN' WHERE username = 'adminqadmin'");
        String admin = login("adminqadmin");

        String createdRule = mvc.perform(post("/api/admin/pricing-rules")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"provider":"adminq","model":"m1","inputCreditsPerK":1,
                                 "outputCreditsPerK":2,"reasoningCreditsPerK":2,
                                 "cachedCreditsPerK":0,"effectiveFrom":"2026-01-01T00:00:00"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.active").value(true))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long ruleId = number(createdRule, "$.id");
        mvc.perform(post("/api/admin/pricing-rules/" + ruleId + "/deactivate")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));
        mvc.perform(get("/api/admin/pricing-rules")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
        mvc.perform(post("/api/admin/pricing-rules/999999/deactivate")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isNotFound());

        Product pack = products.create("adminq-pack", "管理查询包", 200, 20);
        String createdOrder = postJson("/api/orders", user, "adminq-order-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(createdOrder, "$.id");
        postJson("/api/orders/" + orderId + "/payments", user, "adminq-pay-1", "");
        awaitFulfilled(user, orderId);
        String refund = postJson("/api/orders/" + orderId + "/refunds", user, "adminq-refund-1",
                "{\"reason\":\"查询测试\"}");
        String refundNo = JsonPath.read(refund, "$.refundNo");
        mvc.perform(get("/api/refunds").header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/api/refunds/" + refundNo).header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refundNo").value(refundNo))
                .andExpect(jsonPath("$.channelRefundNo").isNotEmpty())
                .andExpect(jsonPath("$.channelStatus").value("SUCCEEDED"));
        mvc.perform(get("/api/admin/refunds?orderId=" + orderId)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].refundNo").value(refundNo));
        mvc.perform(get("/api/admin/refunds/" + refundNo)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.refundNo").value(refundNo));
        mvc.perform(get("/api/admin/refunds")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/usage").header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray())
                .andExpect(jsonPath("$.summary.totalReservations").isNumber());
        mvc.perform(get("/api/admin/usage?userId=1")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0));
        mvc.perform(get("/api/admin/usage")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/audit?targetType=order&targetId=" + orderId)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray());
        mvc.perform(get("/api/admin/audit")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isForbidden());
    }

    @Test
    void archivesDueRowsWithManifestsAndExportsBusinessOrders() throws Exception {
        LocalDateTime oldTime = LocalDateTime.now(java.time.Clock.systemUTC()).minusDays(200);
        jdbc.update("""
                INSERT INTO common_audit
                    (actor_type, actor_id, action, target_type, target_id, detail_json, created_at)
                VALUES ('SYSTEM', 0, 'ARCHIVE_TEST', 'test', 1, '{}', ?)
                """, oldTime);
        jdbc.update("""
                INSERT INTO common_outbox
                    (aggregate_type, aggregate_id, event_type, payload_json, status, attempts,
                     next_attempt_at, created_at, published_at)
                VALUES ('test', 1, 'test.old', '{}', 'PUBLISHED', 0, ?, ?, ?)
                """, oldTime, oldTime, oldTime);
        assertTrue(retentionJob.runOnce() >= 2);
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM common_audit WHERE action = 'ARCHIVE_TEST'
                """, Integer.class));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM common_outbox WHERE event_type = 'test.old'
                """, Integer.class));
        var auditManifests = archiveService.listManifests("audit", 10);
        var outboxManifests = archiveService.listManifests("outbox", 10);
        assertTrue(!auditManifests.isEmpty() && !outboxManifests.isEmpty());
        assertTrue(Files.exists(ARCHIVE_DIR.resolve(auditManifests.get(0).filePath())));
        assertTrue(Files.exists(ARCHIVE_DIR.resolve(outboxManifests.get(0).filePath())));

        String user = register("archiveuser");
        Product pack = products.create("archive-pack", "归档包", 100, 10);
        String created = postJson("/api/orders", user, "archive-order-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(created, "$.id");
        mvc.perform(post("/api/orders/" + orderId + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk());
        jdbc.update("UPDATE ord_orders SET created_at = ? WHERE id = ?", oldTime, orderId);
        var exported = archiveService.exportBusinessOrders(180, 10);
        assertTrue(exported.exported());
        assertEquals("business_orders", exported.manifest().archiveType());
        assertTrue(Files.exists(ARCHIVE_DIR.resolve(exported.manifest().filePath())));
        assertEquals(1, orders.get(orderId).status() == OrderStatus.CLOSED ? 1 : 0);
    }

    private String awaitLateRefund(long orderId, String paymentNo, long amountCents) {
        PaymentTestSupport.await("late refund for order " + orderId + " succeeded", () -> {
            long succeeded = PaymentTestSupport.scalar(jdbc, """
                    SELECT COUNT(*) FROM pay_refunds
                    WHERE order_id = ? AND status = 'SUCCEEDED'
                    """, orderId);
            long refunded = PaymentTestSupport.scalar(jdbc,
                    "SELECT refunded_cents FROM pay_payments WHERE payment_no = ?", paymentNo);
            return succeeded >= 1 && refunded == amountCents;
        });
        return awaitRefundNo(orderId);
    }

    private String awaitRefundNo(long orderId) {
        return jdbc.queryForObject("""
                SELECT refund_no FROM pay_refunds
                WHERE order_id = ? AND status = 'SUCCEEDED'
                ORDER BY id DESC LIMIT 1
                """, String.class, orderId);
    }

    private String login(String username) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\"}";
        String response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }

    private void awaitFulfilled(String token, long orderId) throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            fulfillment.runOnce();
            String body = mvc.perform(get("/api/orders/" + orderId)
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            if ("FULFILLED".equals(JsonPath.read(body, "$.status"))) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("order not fulfilled: " + orderId);
    }

    private String postJson(String path, String token, String idempotencyKey, String body)
            throws Exception {
        return mvc.perform(post(path)
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private void postJsonExpect(String path, String token, String idempotencyKey, String body,
                                int expectedStatus) throws Exception {
        mvc.perform(post(path)
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().is(expectedStatus));
    }

    private String register(String username) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\","
                + "\"displayName\":\"" + username + "\"}";
        String response = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }

    private static long number(String json, String path) {
        return ((Number) JsonPath.read(json, path)).longValue();
    }
}
