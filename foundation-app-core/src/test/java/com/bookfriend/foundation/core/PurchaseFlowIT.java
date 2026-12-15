package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.audit.AuditMapper;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderExceptions;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.PaymentStatus;
import com.bookfriend.foundation.core.payment.PaymentCallbackRecoveryJob;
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
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

    static final String CALLBACK_SECRET = "test-payment-callback-secret-0123456789";
    static final String CALLBACK_TARGET = "/api/payments/mock/callback";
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
    private PaymentCallbackRecoveryJob callbackRecoveryJob;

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
        String refundAgain = postJson("/api/orders/" + orderId + "/refunds", alice, "r-1",
                "{\"reason\":\"测试退款\"}");
        assertEquals((String) JsonPath.read(refund, "$.refundNo"),
                (String) JsonPath.read(refundAgain, "$.refundNo"));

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
        for (int index = 0; index < 6; index++) {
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
            if (cancelWon.get()) {
                assertEquals(OrderStatus.CLOSED, finalOrder.status());
            } else {
                assertTrue(finalOrder.status() == OrderStatus.PAID
                        || finalOrder.status() == OrderStatus.FULFILLED);
            }
        }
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
        String intentAgain = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "async-intent-1", "");
        assertEquals(paymentNo, JsonPath.read(intentAgain, "$.paymentNo"));
        mvc.perform(post("/api/orders/" + orderId + "/payment-intents")
                        .header("Authorization", "Bearer " + user)
                        .header("Idempotency-Key", "async-intent-other"))
                .andExpect(status().isConflict());

        mvc.perform(get("/api/payments/" + paymentNo).header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INITIATED"));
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
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String externalTxnId = JsonPath.read(confirmed, "$.externalTxnId");
        mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        awaitFulfilled(user, orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCredits").value(700));

        String duplicateBody = callbackBody(paymentNo, externalTxnId, 70, "SUCCESS", null);
        callback(duplicateBody, newNonce(), CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.lateRefund").value(false))
                .andExpect(jsonPath("$.payment.status").value("SUCCEEDED"));
        callback(duplicateBody, newNonce(), CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(700));

        mvc.perform(get("/api/admin/payments?orderId=" + orderId)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].paymentNo").value(paymentNo));
        mvc.perform(get("/api/admin/payments/" + paymentNo)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentNo").value(paymentNo));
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
        String failBody = callbackBody(paymentNo, "MOCK-FAIL-" + UUID.randomUUID(), 70,
                "FAILED", "CARD_DECLINED");

        callback(failBody, "nonce-0123456789abcdef", "wrong-secret")
                .andExpect(status().isUnauthorized());
        callback(failBody, "nonce-0123456789abcdef", CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payment.status").value("FAILED"));
        callback(failBody, "nonce-0123456789abcdef", CALLBACK_SECRET)
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isConflict());

        String intent2 = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "cb-intent-2", "");
        String paymentNo2 = JsonPath.read(intent2, "$.paymentNo");
        String wrongAmount = callbackBody(paymentNo2, "MOCK-TXN-" + UUID.randomUUID(), 71,
                "SUCCESS", null);
        callback(wrongAmount, newNonce(), CALLBACK_SECRET)
                .andExpect(status().isConflict());
        mvc.perform(get("/api/payments/" + paymentNo2).header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INITIATED"));

        String successBody = callbackBody(paymentNo2, "MOCK-TXN-" + UUID.randomUUID(), 70,
                "SUCCESS", null);
        callback(successBody, newNonce(), CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.lateRefund").value(false))
                .andExpect(jsonPath("$.payment.status").value("SUCCEEDED"));
        callback(successBody, newNonce(), CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));
        awaitFulfilled(user, orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(70));

        String orderJson2 = postJson("/api/orders", user, "cb-order-2",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId2 = number(orderJson2, "$.id");
        String intent3 = postJson("/api/orders/" + orderId2 + "/payment-intents", user,
                "cb-intent-3", "");
        String paymentNo3 = JsonPath.read(intent3, "$.paymentNo");
        Thread.sleep(20);
        assertTrue(payments.closeStalePayments(0) >= 1);
        assertEquals(PaymentStatus.EXPIRED, payments.get(paymentNo3).status());
        String expiredBody = callbackBody(paymentNo3, "MOCK-TXN-" + UUID.randomUUID(), 70,
                "SUCCESS", null);
        callback(expiredBody, newNonce(), CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.lateRefund").value(false))
                .andExpect(jsonPath("$.payment.status").value("SUCCEEDED"));
        assertEquals(OrderStatus.PAID, orders.get(orderId2).status());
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

        String callbackBody = callbackBody(paymentNo, "MOCK-LATE-" + UUID.randomUUID(), 90,
                "SUCCESS", null);
        String response = callback(callbackBody, newNonce(), CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.lateRefund").value(true))
                .andExpect(jsonPath("$.refundNo").isNotEmpty())
                .andExpect(jsonPath("$.payment.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.payment.refundedCents").value(90))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String refundNo = JsonPath.read(response, "$.refundNo");
        callback(callbackBody, newNonce(), CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));

        mvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.payments.length()").value(1))
                .andExpect(jsonPath("$.payments[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.payments[0].refundedCents").value(90))
                .andExpect(jsonPath("$.refunds.length()").value(1))
                .andExpect(jsonPath("$.refunds[0].refundNo").value(refundNo))
                .andExpect(jsonPath("$.refunds[0].status").value("SUCCEEDED"));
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
        payments.closeStalePayments(15);
        assertEquals(PaymentStatus.CLOSED, payments.get(paymentNo2).status());
        String closedBody = callbackBody(paymentNo2, "MOCK-CLOSED-" + UUID.randomUUID(), 90,
                "SUCCESS", null);
        callback(closedBody, newNonce(), CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lateRefund").value(true))
                .andExpect(jsonPath("$.refundNo").isNotEmpty())
                .andExpect(jsonPath("$.payment.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.payment.refundedCents").value(90));
        assertEquals(OrderStatus.CLOSED, orders.get(orderId2).status());

        String orderJson3 = postJson("/api/orders", user, "late-order-3",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId3 = number(orderJson3, "$.id");
        String intent3 = postJson("/api/orders/" + orderId3 + "/payment-intents", user,
                "late-intent-3", "");
        String paymentNo3 = JsonPath.read(intent3, "$.paymentNo");
        mvc.perform(post("/api/orders/" + orderId3 + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk());
        jdbc.update("UPDATE pay_payments SET created_at = ? WHERE payment_no = ?",
                LocalDateTime.now().minusMinutes(30), paymentNo3);
        payments.closeStalePayments(15);
        assertEquals(PaymentStatus.EXPIRED, payments.get(paymentNo3).status());
        String expiredBody2 = callbackBody(paymentNo3, "MOCK-EXPIRED-" + UUID.randomUUID(), 90,
                "SUCCESS", null);
        callback(expiredBody2, newNonce(), CALLBACK_SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lateRefund").value(true))
                .andExpect(jsonPath("$.refundNo").isNotEmpty())
                .andExpect(jsonPath("$.payment.status").value("SUCCEEDED"));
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
    void unappliedCallbackIsRecoveredAndPayloadMismatchIsRejected() throws Exception {
        String user = register("recoveruser");
        Product pack = products.create("recover-pack", "恢复回调包", 70, 70);
        String created = postJson("/api/orders", user, "recover-order",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(created, "$.id");
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "recover-intent", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        String externalTxnId = "MOCK-RECOVER-" + UUID.randomUUID();
        String payloadSha = "c".repeat(64);
        jdbc.update("""
                INSERT INTO pay_callbacks
                    (payment_no, external_txn_id, payload_sha256, signature, received_at,
                     applied, amount_cents, callback_status, reason, updated_at)
                VALUES (?, ?, ?, 'stored-signature', ?, FALSE, 70, 'SUCCESS', NULL, NULL)
                """, paymentNo, externalTxnId, payloadSha, LocalDateTime.now().minusMinutes(5));

        assertTrue(callbackRecoveryJob.runOnce() >= 1);
        assertEquals(PaymentStatus.SUCCEEDED, payments.get(paymentNo).status());
        assertEquals(OrderStatus.PAID, orders.get(orderId).status());
        assertEquals(Boolean.TRUE, jdbc.queryForObject(
                "SELECT applied FROM pay_callbacks WHERE payment_no = ? AND external_txn_id = ?",
                Boolean.class, paymentNo, externalTxnId));

        String tampered = " " + callbackBody(paymentNo, externalTxnId, 70, "SUCCESS", null);
        callback(tampered, newNonce(), CALLBACK_SECRET)
                .andExpect(status().isConflict());
        assertEquals(PaymentStatus.SUCCEEDED, payments.get(paymentNo).status());
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ? AND external_txn_id = ?",
                Long.class, paymentNo, externalTxnId));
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
        String payloadSha = "b".repeat(64);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Exception> unexpected = Collections.synchronizedList(new ArrayList<>());
        List<PaymentService.CallbackResult> results = Collections.synchronizedList(new ArrayList<>());
        for (int index = 0; index < 4; index++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    results.add(payments.applyCallback(new PaymentService.CallbackCommand(
                            paymentNo, externalTxnId, 100, "SUCCESS", null), payloadSha, "sig"));
                } catch (Exception error) {
                    unexpected.add(error);
                }
            });
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        assertTrue(unexpected.isEmpty(), () -> "unexpected errors: " + unexpected);
        assertEquals(4, results.size());
        long applied = results.stream().filter(result -> !result.duplicate()).count();
        assertEquals(1, applied);
        assertEquals(PaymentStatus.SUCCEEDED, payments.get(paymentNo).status());
        awaitFulfilled(user, orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCredits").value(100));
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
                .andExpect(jsonPath("$.refundNo").value(refundNo));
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

    private ResultActions callback(String body, String nonce, String secret) throws Exception {
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        String signature = HmacSigner.sign(secret, "POST", CALLBACK_TARGET, timestamp, nonce,
                body.getBytes(StandardCharsets.UTF_8));
        return mvc.perform(post(CALLBACK_TARGET)
                .header("X-Payment-Timestamp", timestamp)
                .header("X-Payment-Nonce", nonce)
                .header("X-Payment-Signature", signature)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private static String newNonce() {
        return "nonce-" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String callbackBody(String paymentNo, String externalTxnId, long amountCents,
                                       String status, String reason) {
        return "{\"paymentNo\":\"" + paymentNo + "\",\"externalTxnId\":\"" + externalTxnId
                + "\",\"amountCents\":" + amountCents + ",\"status\":\"" + status
                + "\",\"reason\":" + (reason == null ? "null" : "\"" + reason + "\"") + "}";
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
