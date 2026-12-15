package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.core.payment.MockPayChannelClient;
import com.bookfriend.foundation.core.payment.MockPayTestProcess;
import com.bookfriend.foundation.core.payment.PaymentTestSupport;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.callback.PaymentCallbackInboxWorker;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.refund.RefundChannelDispatcher;
import com.bookfriend.foundation.payment.refund.RefundChannelQueryWorker;
import com.bookfriend.foundation.payment.service.FulfillmentService;
import com.bookfriend.foundation.payment.service.PaymentService;
import com.bookfriend.foundation.wallet.persistence.PayLedgerMapper;
import com.bookfriend.foundation.wallet.persistence.TokenLedgerMapper;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "bookfriend.payment.channel.mode=http",
        "bookfriend.payment.channel.callback-url=",
        "bookfriend.payment.callback-wait-ms=2000",
        "bookfriend.payment.callback.poll-ms=50",
        "bookfriend.payment.channel-sync.poll-ms=3600000",
        "bookfriend.payment.refund.dispatch-poll-ms=50",
        "bookfriend.payment.refund.query-poll-ms=50",
        "bookfriend.payment.refund.query-interval-ms=50",
        "bookfriend.payment.refund.wait-ms=2000",
        "bookfriend.mockpay-recon.cron=0 0 0 1 1 *"
})
@AutoConfigureMockMvc
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MockPayChannelFlowIT {

    static final Path UPLOAD_DIR;
    static final Path ARCHIVE_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-mockpay-uploads-");
            ARCHIVE_DIR = Files.createTempDirectory("bookfriend-mockpay-archive-");
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    static final MockPayTestProcess MOCKPAY;

    static {
        MYSQL.start();
        MOCKPAY = MockPayTestProcess.start(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestSupport.register(registry);
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("bookfriend.uploads.dir", UPLOAD_DIR::toString);
        registry.add("bookfriend.archive.dir", ARCHIVE_DIR::toString);
        registry.add("bookfriend.payment.channel.mode", () -> "http");
        registry.add("bookfriend.payment.channel.base-url", MOCKPAY::baseUrl);
        registry.add("bookfriend.payment.channel.secret",
                () -> PaymentTestSupport.CHANNEL_SECRET);
        registry.add("bookfriend.payment.channel.callback-url", () -> "");
    }

    private final MockPayChannelClient channelApi =
            new MockPayChannelClient(MOCKPAY.baseUrl(), PaymentTestSupport.CHANNEL_SECRET);

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AccountService accounts;

    @Autowired
    private ProductService products;

    @Autowired
    private OrderService orders;

    @Autowired
    private PaymentService payments;

    @Autowired
    private FulfillmentService fulfillment;

    @Autowired
    private PaymentCallbackInboxWorker inboxWorker;

    @Autowired
    private RefundChannelDispatcher refundDispatcher;

    @Autowired
    private RefundChannelQueryWorker refundQueryWorker;

    @Autowired
    private PayLedgerMapper payLedger;

    @Autowired
    private TokenLedgerMapper tokenLedger;

    @BeforeEach
    void resetControlBefore() {
        channelApi.resetControl();
    }

    @AfterEach
    void resetControlAfter() {
        try {
            channelApi.resetControl();
        } catch (RuntimeException ignored) {
        }
    }

    @AfterAll
    static void stopMockPay() {
        MOCKPAY.stop();
    }

    @Test
    @Order(1)
    void paymentLifecycleThroughRealMockPayChannel() throws Exception {
        String user = registerUser("mpayusera");
        Product pack = products.create("mpay-pack-a", "真实渠道支付包", 700, 700);
        long orderId = createOrder(user, "mpay-order-a", pack.id());
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "mpay-intent-a", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        String channelPaymentNo = JsonPath.read(intent, "$.channelPaymentNo");
        assertEquals("INITIATED", JsonPath.read(intent, "$.status"));
        assertTrue(channelPaymentNo.startsWith("MPAY-"));
        assertTrue(((String) JsonPath.read(intent, "$.channelPayUrl"))
                .contains("/mockpay/cashier/" + channelPaymentNo));
        assertEquals("INITIATED", JsonPath.read(intent, "$.channelStatus"));
        MockPayChannelClient.Response channelPayment = channelApi.getPayment(channelPaymentNo);
        assertEquals(200, channelPayment.status());
        assertEquals("INITIATED", JsonPath.read(channelPayment.body(), "$.status"));
        assertEquals(paymentNo, JsonPath.read(channelPayment.body(), "$.merchantPaymentNo"));
        assertEquals(700L,
                ((Number) JsonPath.read(channelPayment.body(), "$.amountCents")).longValue());

        String confirmed = mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.channelStatus").value("PAID"))
                .andExpect(jsonPath("$.channelPaymentNo").value(channelPaymentNo))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String externalTxnId = JsonPath.read(confirmed, "$.externalTxnId");
        assertTrue(externalTxnId.startsWith("MPTXN-"));
        MockPayChannelClient.Response paidChannel = channelApi.getPayment(channelPaymentNo);
        assertEquals("PAID", JsonPath.read(paidChannel.body(), "$.status"));
        assertEquals(externalTxnId, JsonPath.read(paidChannel.body(), "$.externalTxnId"));

        awaitPayment(paymentNo, "SUCCEEDED");
        awaitInboxProcessed(paymentNo, externalTxnId);
        awaitFulfilled(orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCredits").value(700));
        mvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FULFILLED"))
                .andExpect(jsonPath("$.payments[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.payments[0].channelPaymentNo").value(channelPaymentNo))
                .andExpect(jsonPath("$.payments[0].channelStatus").value("PAID"))
                .andExpect(jsonPath("$.payments[0].externalTxnId").value(externalTxnId));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM mp_callback_deliveries
                WHERE merchant_payment_no = ? AND status = 'DELIVERED'
                """, paymentNo));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM pay_callbacks
                WHERE payment_no = ? AND status = 'PROCESSED' AND verified = TRUE
                """, paymentNo));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    @Order(2)
    void delayedCallbackKeepsPaymentNonTerminalUntilDeliveryResumes() throws Exception {
        String user = registerUser("mpayuserb");
        Product pack = products.create("mpay-pack-b", "延迟回调渠道包", 500, 500);
        long orderId = createOrder(user, "mpay-order-b", pack.id());
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "mpay-intent-b", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        String channelPaymentNo = JsonPath.read(intent, "$.channelPaymentNo");

        MockPayChannelClient.Response paused = channelApi.setControl(
                "{\"deliveryEnabled\":false}");
        assertEquals(200, paused.status());
        assertFalse((Boolean) JsonPath.read(paused.body(), "$.deliveryEnabled"));

        String confirmed = mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAYING"))
                .andExpect(jsonPath("$.channelStatus").value("PAID"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals("PAYING", JsonPath.read(confirmed, "$.status"));
        assertEquals("PAID", JsonPath.read(channelApi.getPayment(channelPaymentNo).body(),
                "$.status"));
        assertEquals(OrderStatus.PENDING_PAYMENT, orders.get(orderId).status());
        assertEquals(0L, scalar("""
                SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?
                """, paymentNo));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM mp_callback_deliveries
                WHERE merchant_payment_no = ? AND status = 'NEW'
                """, paymentNo));

        MockPayChannelClient.Response resumed = channelApi.setControl(
                "{\"deliveryEnabled\":true}");
        assertEquals(200, resumed.status());
        awaitPayment(paymentNo, "SUCCEEDED");
        String externalTxnId = payments.get(paymentNo).externalTxnId();
        assertTrue(externalTxnId.startsWith("MPTXN-"));
        awaitInboxProcessed(paymentNo, externalTxnId);
        awaitFulfilled(orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(500));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM mp_callback_deliveries
                WHERE merchant_payment_no = ? AND status = 'DELIVERED'
                """, paymentNo));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    @Order(3)
    void duplicateCallbacksSettleOnlyOnce() throws Exception {
        String user = registerUser("mpayuserc");
        Product pack = products.create("mpay-pack-c", "重复回调渠道包", 300, 300);
        long orderId = createOrder(user, "mpay-order-c", pack.id());
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "mpay-intent-c", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        String channelPaymentNo = JsonPath.read(intent, "$.channelPaymentNo");

        MockPayChannelClient.Response control = channelApi.setControl(
                "{\"duplicateCallbacks\":2}");
        assertEquals(200, control.status());
        assertEquals(2, ((Number) JsonPath.read(control.body(), "$.duplicateCallbacks"))
                .intValue());

        mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk());
        awaitPayment(paymentNo, "SUCCEEDED");
        String externalTxnId = payments.get(paymentNo).externalTxnId();
        awaitInboxProcessed(paymentNo, externalTxnId);
        PaymentTestSupport.await("duplicate deliveries all delivered", () -> scalar("""
                SELECT COUNT(*) FROM mp_callback_deliveries
                WHERE merchant_payment_no = ? AND status = 'DELIVERED'
                """, paymentNo) == 3L);
        awaitFulfilled(orderId);

        assertEquals(3L, scalar("""
                SELECT COUNT(*) FROM mp_callback_deliveries
                WHERE merchant_payment_no = ? AND attempt_count = 1
                """, paymentNo));
        assertEquals(1L, scalar("""
                SELECT COUNT(DISTINCT event_id) FROM mp_callback_deliveries
                WHERE merchant_payment_no = ?
                """, paymentNo));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM pay_callbacks
                WHERE payment_no = ? AND status = 'PROCESSED'
                """, paymentNo));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?
                """, paymentNo));
        assertEquals(300L, scalar("""
                SELECT available_credits FROM wlt_accounts
                WHERE user_id = (SELECT user_id FROM pay_payments WHERE payment_no = ?)
                """, paymentNo));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM common_outbox
                WHERE event_type = 'payment.succeeded' AND payload_json LIKE ?
                """, "%" + paymentNo + "%"));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM common_audit
                WHERE action = 'ORDER_PAY' AND target_id = ?
                """, orderId));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    @Order(4)
    void failedCallbackDeliveryIsRetriedAndThenSucceeds() throws Exception {
        String user = registerUser("mpayuserd");
        Product pack = products.create("mpay-pack-d", "回调重试渠道包", 400, 400);
        long orderId = createOrder(user, "mpay-order-d", pack.id());
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "mpay-intent-d", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        String channelPaymentNo = JsonPath.read(intent, "$.channelPaymentNo");

        MockPayChannelClient.Response control = channelApi.setControl(
                "{\"failCallbackAttempts\":1}");
        assertEquals(200, control.status());
        assertEquals(1, ((Number) JsonPath.read(control.body(), "$.failCallbackAttempts"))
                .intValue());

        mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk());
        awaitPayment(paymentNo, "SUCCEEDED");
        String externalTxnId = payments.get(paymentNo).externalTxnId();
        awaitInboxProcessed(paymentNo, externalTxnId);
        awaitFulfilled(orderId);

        assertEquals("PAID", JsonPath.read(channelApi.getPayment(channelPaymentNo).body(),
                "$.status"));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM mp_callback_deliveries
                WHERE merchant_payment_no = ? AND status = 'DELIVERED'
                  AND attempt_count = 2 AND last_error IS NULL AND delivered_at IS NOT NULL
                """, paymentNo));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM pay_callbacks
                WHERE payment_no = ? AND status = 'PROCESSED' AND attempt_count = 1
                """, paymentNo));
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(400));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    @Order(5)
    void failedPaymentThenChannelLateSuccessSettlesOutOfOrder() throws Exception {
        String user = registerUser("mpayusere");
        Product pack = products.create("mpay-pack-e", "乱序回调渠道包", 450, 450);
        long orderId = createOrder(user, "mpay-order-e", pack.id());
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "mpay-intent-e", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        String channelPaymentNo = JsonPath.read(intent, "$.channelPaymentNo");

        String failed = mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"result\":\"FAILED\",\"reason\":\"CARD_DECLINED\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals("FAILED", JsonPath.read(failed, "$.status"));
        awaitPayment(paymentNo, "FAILED");
        MockPayChannelClient.Response failedChannel = channelApi.getPayment(channelPaymentNo);
        assertEquals("FAILED", JsonPath.read(failedChannel.body(), "$.status"));
        String failedTxn = JsonPath.read(failedChannel.body(), "$.externalTxnId");
        assertTrue(failedTxn.startsWith("MPFAIL-"));
        awaitInboxProcessed(paymentNo, failedTxn);
        assertEquals(OrderStatus.PENDING_PAYMENT, orders.get(orderId).status());

        MockPayChannelClient.Response lateSuccess = channelApi.confirmPayment(channelPaymentNo,
                "SUCCESS", null);
        assertEquals(200, lateSuccess.status());
        assertEquals("PAID", JsonPath.read(lateSuccess.body(), "$.status"));
        String successTxn = JsonPath.read(lateSuccess.body(), "$.externalTxnId");
        assertTrue(successTxn.startsWith("MPTXN-"));
        awaitPayment(paymentNo, "SUCCEEDED");
        awaitInboxProcessed(paymentNo, successTxn);
        awaitFulfilled(orderId);

        Payment settled = payments.get(paymentNo);
        assertEquals("SUCCEEDED", settled.status().name());
        assertEquals(successTxn, settled.externalTxnId());
        assertEquals(OrderStatus.FULFILLED, orders.get(orderId).status());
        assertEquals(2L, scalar("""
                SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?
                """, paymentNo));
        assertEquals(2L, scalar("""
                SELECT COUNT(*) FROM pay_callbacks
                WHERE payment_no = ? AND status = 'PROCESSED'
                """, paymentNo));
        assertEquals(2L, scalar("""
                SELECT COUNT(*) FROM mp_callback_deliveries
                WHERE merchant_payment_no = ? AND status = 'DELIVERED'
                """, paymentNo));
        assertEquals(0L, scalar("""
                SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?
                """, orderId));
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(450));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    @Order(6)
    void lateSuccessAfterCancelIsAutoRefundedThroughChannel() throws Exception {
        String user = registerUser("mpayuserf");
        Product pack = products.create("mpay-pack-f", "迟到支付渠道包", 900, 900);
        long orderId = createOrder(user, "mpay-order-f", pack.id());
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "mpay-intent-f", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        String channelPaymentNo = JsonPath.read(intent, "$.channelPaymentNo");
        mvc.perform(post("/api/orders/" + orderId + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));

        MockPayChannelClient.Response lateSuccess = channelApi.confirmPayment(channelPaymentNo,
                "SUCCESS", null);
        assertEquals(200, lateSuccess.status());
        assertEquals("PAID", JsonPath.read(lateSuccess.body(), "$.status"));
        String externalTxnId = JsonPath.read(lateSuccess.body(), "$.externalTxnId");

        awaitPayment(paymentNo, "SUCCEEDED");
        awaitInboxProcessed(paymentNo, externalTxnId);
        PaymentTestSupport.await("late refund created for order " + orderId,
                () -> refundNoFor(orderId) != null);
        String refundNo = refundNoFor(orderId);
        awaitRefund(refundNo, "SUCCEEDED");

        assertEquals(OrderStatus.CLOSED, orders.get(orderId).status());
        Payment settled = payments.get(paymentNo);
        assertEquals("SUCCEEDED", settled.status().name());
        assertEquals(externalTxnId, settled.externalTxnId());
        assertEquals(900L, settled.refundedCents());
        assertEquals(900L, scalar("""
                SELECT amount_cents FROM pay_refunds WHERE refund_no = ?
                """, refundNo));
        assertEquals("LATE_PAYMENT_AUTO_REFUND", scalarString("""
                SELECT reason FROM pay_refunds WHERE refund_no = ?
                """, refundNo));
        assertEquals("SUCCEEDED", scalarString("""
                SELECT status FROM pay_refunds WHERE refund_no = ?
                """, refundNo));
        String channelRefundNo = scalarString("""
                SELECT channel_refund_no FROM pay_refunds WHERE refund_no = ?
                """, refundNo);
        assertTrue(channelRefundNo.startsWith("MREF-"));
        assertEquals("SUCCEEDED", scalarString("""
                SELECT channel_status FROM pay_refunds WHERE refund_no = ?
                """, refundNo));
        assertEquals("SUCCEEDED", JsonPath.read(channelApi.getRefund(channelRefundNo).body(),
                "$.status"));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM mp_refund_orders
                WHERE merchant_refund_no = ? AND status = 'SUCCEEDED'
                """, refundNo));
        assertTrue(scalar("""
                SELECT COUNT(*) FROM pay_refund_attempts
                WHERE refund_no = ? AND operation = 'CREATE'
                """, refundNo) >= 1);
        mvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"))
                .andExpect(jsonPath("$.payments[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.payments[0].refundedCents").value(900))
                .andExpect(jsonPath("$.refunds.length()").value(1))
                .andExpect(jsonPath("$.refunds[0].refundNo").value(refundNo))
                .andExpect(jsonPath("$.refunds[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.refunds[0].channelRefundNo").value(channelRefundNo))
                .andExpect(jsonPath("$.refunds[0].channelStatus").value("SUCCEEDED"));
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(0));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    @Order(7)
    void processingRefundOnlyDeductsAfterChannelCompletion() throws Exception {
        String user = registerUser("mpayuserg");
        Product pack = products.create("mpay-pack-g", "手工完成退款包", 1000, 1000);
        long orderId = createOrder(user, "mpay-order-g", pack.id());
        String paid = postJson("/api/orders/" + orderId + "/payments", user, "mpay-pay-g", "");
        assertEquals("SUCCEEDED", JsonPath.read(paid, "$.status"));
        awaitFulfilled(orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(1000));

        MockPayChannelClient.Response control = channelApi.setControl(
                "{\"autoCompleteRefunds\":false}");
        assertEquals(200, control.status());
        assertFalse((Boolean) JsonPath.read(control.body(), "$.autoCompleteRefunds"));

        String createdRefund = postJson("/api/orders/" + orderId + "/refunds", user,
                "mpay-refund-g", "{\"reason\":\"手工完成退款\"}");
        String refundNo = JsonPath.read(createdRefund, "$.refundNo");
        assertEquals("PROCESSING", JsonPath.read(createdRefund, "$.status"));
        String channelRefundNo = JsonPath.read(createdRefund, "$.channelRefundNo");
        assertTrue(channelRefundNo.startsWith("MREF-"));
        assertEquals("PROCESSING", JsonPath.read(createdRefund, "$.channelStatus"));

        assertEquals("PROCESSING", scalarString("""
                SELECT status FROM pay_refunds WHERE refund_no = ?
                """, refundNo));
        assertEquals(0L, scalar("""
                SELECT refunded_cents FROM pay_payments WHERE order_id = ?
                """, orderId));
        assertEquals(1000L, scalar("""
                SELECT available_credits FROM wlt_accounts
                WHERE user_id = (SELECT user_id FROM pay_payments WHERE order_id = ?)
                """, orderId));
        assertEquals("ACTIVE", scalarString("""
                SELECT status FROM wlt_credit_lots WHERE source_order_id = ?
                """, orderId));
        assertEquals(OrderStatus.FULFILLED, orders.get(orderId).status());
        assertEquals("PROCESSING", JsonPath.read(channelApi.getRefund(channelRefundNo).body(),
                "$.status"));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM pay_refund_attempts
                WHERE refund_no = ? AND operation = 'CREATE' AND result = 'PROCESSING'
                """, refundNo));

        MockPayChannelClient.Response completed = channelApi.completeRefund(channelRefundNo,
                "SUCCEEDED", null);
        assertEquals(200, completed.status());
        assertEquals("SUCCEEDED", JsonPath.read(completed.body(), "$.status"));

        awaitRefund(refundNo, "SUCCEEDED");
        assertEquals("SUCCEEDED", scalarString("""
                SELECT status FROM pay_refunds WHERE refund_no = ?
                """, refundNo));
        assertNotNull(scalarString("""
                SELECT succeeded_at FROM pay_refunds WHERE refund_no = ?
                """, refundNo));
        assertNotNull(scalarString("""
                SELECT channel_completed_at FROM pay_refunds WHERE refund_no = ?
                """, refundNo));
        assertEquals(1000L, scalar("""
                SELECT refunded_cents FROM pay_payments WHERE order_id = ?
                """, orderId));
        assertEquals(0L, scalar("""
                SELECT available_credits FROM wlt_accounts
                WHERE user_id = (SELECT user_id FROM pay_payments WHERE order_id = ?)
                """, orderId));
        assertEquals("REFUNDED", scalarString("""
                SELECT status FROM wlt_credit_lots WHERE source_order_id = ?
                """, orderId));
        assertEquals(OrderStatus.REFUNDED, orders.get(orderId).status());
        assertTrue(scalar("""
                SELECT COUNT(*) FROM pay_refund_attempts
                WHERE refund_no = ? AND operation = 'QUERY' AND result = 'SUCCESS'
                """, refundNo) >= 1);
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?
                """, orderId));
        assertEquals(1L, scalar("""
                SELECT COUNT(*) FROM common_audit
                WHERE action = 'ORDER_REFUND' AND target_id = ?
                """, orderId));
        mvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.status").value("REFUNDED"))
                .andExpect(jsonPath("$.refunds[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.refunds[0].channelRefundNo").value(channelRefundNo))
                .andExpect(jsonPath("$.refunds[0].channelStatus").value("SUCCEEDED"));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    @Order(8)
    void autoCompletedRefundSettlesThroughQueryWorker() throws Exception {
        String user = registerUser("mpayuserh");
        Product pack = products.create("mpay-pack-h", "自动完成退款包", 550, 550);
        long orderId = createOrder(user, "mpay-order-h", pack.id());
        String paid = postJson("/api/orders/" + orderId + "/payments", user, "mpay-pay-h", "");
        assertEquals("SUCCEEDED", JsonPath.read(paid, "$.status"));
        awaitFulfilled(orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(550));

        MockPayChannelClient.Response control = channelApi.setControl(
                "{\"autoCompleteRefunds\":true,\"refundCompletionDelayMillis\":300}");
        assertEquals(200, control.status());

        String createdRefund = postJson("/api/orders/" + orderId + "/refunds", user,
                "mpay-refund-h", "{\"reason\":\"自动完成退款\"}");
        String refundNo = JsonPath.read(createdRefund, "$.refundNo");
        assertEquals("PROCESSING", JsonPath.read(createdRefund, "$.status"));
        String channelRefundNo = JsonPath.read(createdRefund, "$.channelRefundNo");
        assertTrue(channelRefundNo.startsWith("MREF-"));

        awaitRefund(refundNo, "SUCCEEDED");
        assertEquals("SUCCEEDED", scalarString("""
                SELECT status FROM pay_refunds WHERE refund_no = ?
                """, refundNo));
        assertEquals("SUCCEEDED", JsonPath.read(channelApi.getRefund(channelRefundNo).body(),
                "$.status"));
        assertEquals(550L, scalar("""
                SELECT refunded_cents FROM pay_payments WHERE order_id = ?
                """, orderId));
        assertEquals(OrderStatus.REFUNDED, orders.get(orderId).status());
        assertEquals(0L, scalar("""
                SELECT available_credits FROM wlt_accounts
                WHERE user_id = (SELECT user_id FROM pay_payments WHERE order_id = ?)
                """, orderId));
        assertTrue(scalar("""
                SELECT COUNT(*) FROM pay_refund_attempts
                WHERE refund_no = ? AND operation = 'QUERY'
                """, refundNo) >= 1);
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    @Order(9)
    void reconciliationReportsOkForConsistentChannelAndCoreData() throws Exception {
        String admin = adminToken();
        String body = runRecon(admin);
        assertReconOk(body);

        Number reportId = JsonPath.read(body, "$.id");
        assertNotNull(reportId);
        assertEquals("manual", JsonPath.read(body, "$.scope"));
        assertTrue(scalar("""
                SELECT COUNT(*) FROM mockpay_recon_reports
                WHERE id = ? AND status = 'OK'
                """, reportId.longValue()) == 1L);

        String latest = mvc.perform(get("/api/admin/payments/mockpay-recon/latest")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OK"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(reportId.longValue(), ((Number) JsonPath.read(latest, "$.id")).longValue());

        mvc.perform(get("/api/admin/payments/mockpay-recon/reports/" + reportId.longValue())
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(reportId.intValue()))
                .andExpect(jsonPath("$.status").value("OK"));

        String reports = mvc.perform(get("/api/admin/payments/mockpay-recon/reports?limit=5")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(reportId.intValue()))
                .andExpect(jsonPath("$.items[0].status").value("OK"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(((List<Object>) JsonPath.read(reports, "$.items")).size() >= 1);

        String adminOnly = mvc.perform(get("/api/admin/payments/mockpay-recon/latest")
                        .header("Authorization", "Bearer " + registerUser("mpayuserreadonly")))
                .andExpect(status().isForbidden())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertNotNull(adminOnly);
    }

    @Test
    @Order(10)
    void deadCallbackIsRecoveredByChannelSyncAndReconStaysClean() throws Exception {
        String admin = adminToken();
        String user = registerUser("mpayuseri");
        Product pack = products.create("mpay-pack-i", "死信回调渠道包", 600, 600);
        long orderId = createOrder(user, "mpay-order-i", pack.id());
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "mpay-intent-i", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        String channelPaymentNo = JsonPath.read(intent, "$.channelPaymentNo");

        MockPayChannelClient.Response control = channelApi.setControl(
                "{\"failCallbackAttempts\":20}");
        assertEquals(200, control.status());
        mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk());
        PaymentTestSupport.await("mockpay callback delivery becomes DEAD", () -> scalar("""
                SELECT COUNT(*) FROM mp_callback_deliveries
                WHERE merchant_payment_no = ? AND status = 'DEAD'
                """, paymentNo) == 1L);
        assertEquals(3L, scalar("""
                SELECT attempt_count FROM mp_callback_deliveries
                WHERE merchant_payment_no = ? AND status = 'DEAD'
                """, paymentNo));
        assertNotNull(scalarString("""
                SELECT last_error FROM mp_callback_deliveries
                WHERE merchant_payment_no = ? AND status = 'DEAD'
                """, paymentNo));
        assertEquals("PAYING", PaymentTestSupport.paymentStatus(jdbc, paymentNo));
        assertEquals(OrderStatus.PENDING_PAYMENT, orders.get(orderId).status());
        assertEquals(0L, scalar("""
                SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?
                """, paymentNo));
        PaymentTestSupport.await("mockpay dead delivery is exported to metrics", () -> {
            try {
                String metrics = channelApi.actuator("/actuator/prometheus");
                return metrics.contains("mockpay_callback_delivery_total{result=\"dead\"}")
                        && metrics.contains("mockpay_callback_delivery_dead 1.0");
            } catch (RuntimeException ignored) {
                return false;
            }
        });

        String synced = mvc.perform(post("/api/admin/payments/" + paymentNo + "/sync")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.channelStatus").value("PAID"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String externalTxnId = JsonPath.read(synced, "$.externalTxnId");
        assertEquals(JsonPath.read(channelApi.getPayment(channelPaymentNo).body(),
                "$.externalTxnId"), externalTxnId);
        awaitFulfilled(orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(600));
        assertEquals(0L, scalar("""
                SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?
                """, paymentNo));

        jdbc.update("DELETE FROM mp_callback_deliveries WHERE merchant_payment_no = ?",
                paymentNo);
        String recon = runRecon(admin);
        assertReconOk(recon);
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    @Order(11)
    void reconciliationDetectsTamperedPaymentsRefundsAndCallbacks() throws Exception {
        String admin = adminToken();
        String user = registerUser("mpayuserj");
        Product pack = products.create("mpay-pack-j", "对账篡改包", 800, 800);
        long orderId = createOrder(user, "mpay-order-j", pack.id());
        String paid = postJson("/api/orders/" + orderId + "/payments", user, "mpay-pay-j", "");
        String paymentNo = JsonPath.read(paid, "$.paymentNo");
        assertEquals("SUCCEEDED", JsonPath.read(paid, "$.status"));
        awaitFulfilled(orderId);
        String createdRefund = postJson("/api/orders/" + orderId + "/refunds", user,
                "mpay-refund-j", "{\"reason\":\"对账退款\"}");
        String refundNo = JsonPath.read(createdRefund, "$.refundNo");
        awaitRefund(refundNo, "SUCCEEDED");
        String channelPaymentNo = scalarString("""
                SELECT channel_payment_no FROM pay_payments WHERE payment_no = ?
                """, paymentNo);
        String channelRefundNo = scalarString("""
                SELECT channel_refund_no FROM pay_refunds WHERE refund_no = ?
                """, refundNo);
        String externalTxnId = scalarString("""
                SELECT external_txn_id FROM pay_payments WHERE payment_no = ?
                """, paymentNo);
        assertReconOk(runRecon(admin));

        try {
            jdbc.update("UPDATE pay_payments SET status = 'FAILED' WHERE payment_no = ?",
                    paymentNo);
            String mismatch = runRecon(admin);
            assertMismatch(mismatch);
            assertCheckDetailContains(mismatch, "paymentSuccessMismatch", paymentNo);
        } finally {
            jdbc.update("UPDATE pay_payments SET status = 'SUCCEEDED' WHERE payment_no = ?",
                    paymentNo);
        }
        assertReconOk(runRecon(admin));

        try {
            jdbc.update("""
                    UPDATE mp_payment_orders SET status = 'FAILED' WHERE channel_payment_no = ?
                    """, channelPaymentNo);
            String mismatch = runRecon(admin);
            assertMismatch(mismatch);
            assertCheckDetailContains(mismatch, "paymentSuccessMismatch", paymentNo);
        } finally {
            jdbc.update("""
                    UPDATE mp_payment_orders SET status = 'PAID' WHERE channel_payment_no = ?
                    """, channelPaymentNo);
        }
        assertReconOk(runRecon(admin));

        try {
            jdbc.update("""
                    UPDATE pay_payments SET amount_cents = amount_cents + 1 WHERE payment_no = ?
                    """, paymentNo);
            String mismatch = runRecon(admin);
            assertMismatch(mismatch);
            assertCheckDetailContains(mismatch, "paymentAmountMismatch", paymentNo);
        } finally {
            jdbc.update("""
                    UPDATE pay_payments SET amount_cents = amount_cents - 1 WHERE payment_no = ?
                    """, paymentNo);
        }
        assertReconOk(runRecon(admin));

        try {
            jdbc.update("UPDATE pay_refunds SET status = 'FAILED' WHERE refund_no = ?", refundNo);
            String mismatch = runRecon(admin);
            assertMismatch(mismatch);
            assertCheckDetailContains(mismatch, "refundStateMismatch", refundNo);
        } finally {
            jdbc.update("UPDATE pay_refunds SET status = 'SUCCEEDED' WHERE refund_no = ?",
                    refundNo);
        }
        assertReconOk(runRecon(admin));

        try {
            jdbc.update("""
                    UPDATE mp_refund_orders SET status = 'FAILED' WHERE channel_refund_no = ?
                    """, channelRefundNo);
            String mismatch = runRecon(admin);
            assertMismatch(mismatch);
            assertCheckDetailContains(mismatch, "refundStateMismatch", refundNo);
        } finally {
            jdbc.update("""
                    UPDATE mp_refund_orders SET status = 'SUCCEEDED' WHERE channel_refund_no = ?
                    """, channelRefundNo);
        }
        assertReconOk(runRecon(admin));

        try {
            jdbc.update("""
                    UPDATE mp_callback_deliveries SET status = 'DEAD'
                    WHERE merchant_payment_no = ?
                    """, paymentNo);
            String mismatch = runRecon(admin);
            assertMismatch(mismatch);
            assertCheckDetailContains(mismatch, "callbackDead", externalTxnId);
        } finally {
            jdbc.update("""
                    UPDATE mp_callback_deliveries SET status = 'DELIVERED'
                    WHERE merchant_payment_no = ?
                    """, paymentNo);
        }
        assertReconOk(runRecon(admin));

        try {
            jdbc.update("""
                    UPDATE pay_callbacks SET status = 'DEAD' WHERE payment_no = ?
                    """, paymentNo);
            String mismatch = runRecon(admin);
            assertMismatch(mismatch);
            assertCheckDetailContains(mismatch, "callbackNotProcessed", externalTxnId);
            assertCheckDetailContains(mismatch, "callbackDead", externalTxnId);
        } finally {
            jdbc.update("""
                    UPDATE pay_callbacks SET status = 'PROCESSED' WHERE payment_no = ?
                    """, paymentNo);
        }
        assertReconOk(runRecon(admin));

        jdbc.update("DELETE FROM pay_callbacks WHERE payment_no = ?", paymentNo);
        String missing = runRecon(admin);
        assertMismatch(missing);
        assertCheckDetailContains(missing, "callbackMissing", externalTxnId);
        Long reports = jdbc.queryForObject("""
                SELECT COUNT(*) FROM mockpay_recon_reports WHERE status = 'MISMATCH'
                """, Long.class);
        assertTrue(reports != null && reports >= 1);
    }

    private void assertMismatch(String body) {
        assertEquals("MISMATCH", JsonPath.read(body, "$.status"), () -> "body=" + body);
        assertTrue(((Number) JsonPath.read(body, "$.mismatchCount")).intValue() >= 1,
                () -> "mismatchCount should be positive, body=" + body);
    }

    private void assertReconOk(String body) {
        assertEquals("OK", JsonPath.read(body, "$.status"), () -> "recon not ok, body=" + body);
        assertEquals(0, ((Number) JsonPath.read(body, "$.mismatchCount")).intValue(),
                () -> "recon mismatchCount not zero, body=" + body);
        for (String name : List.of("paymentMissingCore", "paymentAmountMismatch",
                "paymentSuccessMismatch", "paymentSuccessTxnMismatch", "refundMissingCore",
                "refundAmountMismatch", "refundStateMismatch", "callbackMissing",
                "callbackNotProcessed", "callbackDead", "callbackCrossPayment")) {
            assertCheck(body, name, true);
        }
    }

    private static void assertCheck(String body, String name, boolean expectedOk) {
        List<Boolean> results = JsonPath.read(body,
                "$.checks[?(@.name == '" + name + "')].ok");
        assertFalse(results.isEmpty(), () -> "缺少对账检查项 " + name + "，body=" + body);
        assertTrue(results.stream().allMatch(ok -> ok == expectedOk),
                () -> "对账检查项 " + name + " 期望 ok=" + expectedOk + "，实际=" + results
                        + "，body=" + body);
    }

    private static void assertCheckDetailContains(String body, String name,
                                                  String... identifiers) {
        assertCheck(body, name, false);
        List<Object> entries = JsonPath.read(body, "$.checks[?(@.name == '" + name + "')]");
        String text = entries.toString();
        for (String identifier : identifiers) {
            assertTrue(text.contains(identifier),
                    () -> "对账差异未包含 " + identifier + "，check=" + name + "，entries=" + text);
        }
    }

    private String runRecon(String admin) throws Exception {
        return mvc.perform(post("/api/admin/payments/mockpay-recon/run?scope=manual")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private void awaitPayment(String paymentNo, String expected) {
        PaymentTestSupport.await("payment " + paymentNo + " -> " + expected, () -> {
            try {
                inboxWorker.pollOnce();
            } catch (RuntimeException ignored) {
            }
            return expected.equals(PaymentTestSupport.paymentStatus(jdbc, paymentNo));
        });
    }

    private void awaitInboxProcessed(String paymentNo, String externalTxnId) {
        PaymentTestSupport.awaitInbox("callback (" + paymentNo + "," + externalTxnId
                        + ") processed", inboxWorker,
                () -> "PROCESSED".equals(
                        PaymentTestSupport.inboxStatus(jdbc, paymentNo, externalTxnId)));
    }

    private void awaitRefund(String refundNo, String expected) {
        PaymentTestSupport.await("refund " + refundNo + " -> " + expected, () -> {
            try {
                refundDispatcher.dispatchOnce();
            } catch (RuntimeException ignored) {
            }
            try {
                refundQueryWorker.pollOnce();
            } catch (RuntimeException ignored) {
            }
            return expected.equals(PaymentTestSupport.refundStatus(jdbc, refundNo));
        });
    }

    private void awaitFulfilled(long orderId) {
        PaymentTestSupport.await("order " + orderId + " fulfilled", () -> {
            fulfillment.runOnce();
            return orders.get(orderId).status() == OrderStatus.FULFILLED;
        });
    }

    private String refundNoFor(long orderId) {
        return jdbc.query("""
                SELECT refund_no FROM pay_refunds
                WHERE order_id = ? ORDER BY id DESC LIMIT 1
                """, resultSet -> resultSet.next() ? resultSet.getString(1) : null, orderId);
    }

    private long scalar(String sql, Object... args) {
        return PaymentTestSupport.scalar(jdbc, sql, args);
    }

    private String scalarString(String sql, Object... args) {
        return jdbc.query(sql, resultSet -> resultSet.next() ? resultSet.getString(1) : null,
                args);
    }

    private String adminToken() throws Exception {
        try {
            accounts.register("mpayadmin", "Password123", "mpayadmin");
        } catch (RuntimeException ignored) {
        }
        jdbc.update("UPDATE acct_users SET role = 'ADMIN' WHERE username = 'mpayadmin'");
        return login("mpayadmin");
    }

    private String login(String username) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\"}";
        String response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }

    private String registerUser(String username) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\","
                + "\"displayName\":\"" + username + "\"}";
        String response = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }

    private long createOrder(String token, String idempotencyKey, long productId)
            throws Exception {
        String created = postJson("/api/orders", token, idempotencyKey,
                "{\"productId\":" + productId + ",\"quantity\":1}");
        return ((Number) JsonPath.read(created, "$.id")).longValue();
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
}
