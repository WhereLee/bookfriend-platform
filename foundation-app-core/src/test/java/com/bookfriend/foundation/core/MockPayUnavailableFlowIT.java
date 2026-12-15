package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import com.bookfriend.foundation.payment.service.FulfillmentService;
import com.bookfriend.foundation.payment.service.PaymentService;
import com.bookfriend.foundation.wallet.persistence.PayLedgerMapper;
import com.bookfriend.foundation.wallet.persistence.TokenLedgerMapper;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
class MockPayUnavailableFlowIT {

    static final Path UPLOAD_DIR;
    static final Path ARCHIVE_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-mockpay-down-uploads-");
            ARCHIVE_DIR = Files.createTempDirectory("bookfriend-mockpay-down-archive-");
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
    private PayLedgerMapper payLedger;

    @Autowired
    private TokenLedgerMapper tokenLedger;

    @Autowired
    private Clock clock;

    @BeforeEach
    void ensureChannelUpBefore() {
        if (!MOCKPAY.isRunning()) {
            MOCKPAY.startAgain();
        }
    }

    @AfterEach
    void ensureChannelUpAfter() {
        if (!MOCKPAY.isRunning()) {
            MOCKPAY.startAgain();
        }
    }

    @AfterAll
    static void stopMockPay() {
        MOCKPAY.stop();
    }

    @Test
    void createIntentAndPayWhenChannelDownReturn503AndRecover() throws Exception {
        String user = registerUser("mpdownusera");
        Product pack = products.create("mpdown-pack-a", "渠道不可用恢复包", 300, 300);
        long intentOrderId = createOrder(user, "mpdown-order-a", pack.id());
        long payOrderId = createOrder(user, "mpdown-order-b", pack.id());

        MOCKPAY.stop();
        try {
            assertFalse(MOCKPAY.isRunning());
            mvc.perform(post("/api/orders/" + intentOrderId + "/payment-intents")
                            .header("Authorization", "Bearer " + user)
                            .header("Idempotency-Key", "mpdown-intent-a")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(""))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("UNAVAILABLE"));
            mvc.perform(post("/api/orders/" + payOrderId + "/payments")
                            .header("Authorization", "Bearer " + user)
                            .header("Idempotency-Key", "mpdown-pay-b")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(""))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("UNAVAILABLE"));

            String intentPaymentNo = jdbc.queryForObject("""
                    SELECT payment_no FROM pay_payments WHERE order_id = ?
                    """, String.class, intentOrderId);
            assertNotNull(intentPaymentNo);
            assertPaymentUnknown(intentPaymentNo);

            String payPaymentNo = jdbc.queryForObject("""
                    SELECT payment_no FROM pay_payments WHERE order_id = ?
                    """, String.class, payOrderId);
            assertNotNull(payPaymentNo);
            assertPaymentUnknown(payPaymentNo);
            assertEquals(0L, scalar("""
                    SELECT COUNT(*) FROM pay_callbacks WHERE payment_no IN (?, ?)
                    """, intentPaymentNo, payPaymentNo));
            assertEquals(OrderStatus.PENDING_PAYMENT, orders.get(intentOrderId).status());
            assertEquals(OrderStatus.PENDING_PAYMENT, orders.get(payOrderId).status());
        } finally {
            MOCKPAY.startAgain();
        }

        jdbc.update("UPDATE pay_payments SET created_at = ? WHERE order_id = ?",
                LocalDateTime.now(clock).minusMinutes(2), intentOrderId);
        String admin = adminToken();
        String channelSync = mvc.perform(post("/api/admin/payments/channel-sync/run")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.processed").isNumber())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(((Number) JsonPath.read(channelSync, "$.processed")).intValue() >= 1);

        String intentPaymentNo = jdbc.queryForObject("""
                SELECT payment_no FROM pay_payments WHERE order_id = ?
                """, String.class, intentOrderId);
        String recovered = mvc.perform(get("/api/admin/payments/" + intentPaymentNo)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INITIATED"))
                .andExpect(jsonPath("$.channelStatus").value("INITIATED"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String channelPaymentNo = JsonPath.read(recovered, "$.channelPaymentNo");
        assertTrue(channelPaymentNo.startsWith("MPAY-"));
        assertEquals(200, channelApi.getPayment(channelPaymentNo).status());

        String replayedIntent = postJson("/api/orders/" + intentOrderId + "/payment-intents",
                user, "mpdown-intent-a", "");
        assertEquals(intentPaymentNo, JsonPath.read(replayedIntent, "$.paymentNo"));
        assertEquals(channelPaymentNo, JsonPath.read(replayedIntent, "$.channelPaymentNo"));
        assertEquals("INITIATED", JsonPath.read(replayedIntent, "$.status"));
        mvc.perform(post("/api/payments/" + intentPaymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.channelStatus").value("PAID"));
        awaitFulfilled(intentOrderId);

        String replayedPay = postJson("/api/orders/" + payOrderId + "/payments", user,
                "mpdown-pay-b", "");
        assertEquals("SUCCEEDED", JsonPath.read(replayedPay, "$.status"));
        assertEquals("PAID", JsonPath.read(replayedPay, "$.channelStatus"));
        awaitFulfilled(payOrderId);

        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCredits").value(600));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void confirmWhenChannelDownReturns503AndRecoversAfterRestart() throws Exception {
        String user = registerUser("mpdownuserb");
        Product pack = products.create("mpdown-pack-b", "确认不可用恢复包", 350, 350);
        long orderId = createOrder(user, "mpdown-order-c", pack.id());
        String intent = postJson("/api/orders/" + orderId + "/payment-intents", user,
                "mpdown-intent-c", "");
        String paymentNo = JsonPath.read(intent, "$.paymentNo");
        String channelPaymentNo = JsonPath.read(intent, "$.channelPaymentNo");
        assertTrue(channelPaymentNo.startsWith("MPAY-"));
        assertEquals("INITIATED", JsonPath.read(
                channelApi.getPayment(channelPaymentNo).body(), "$.status"));

        MOCKPAY.stop();
        try {
            mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                            .header("Authorization", "Bearer " + user))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("UNAVAILABLE"));
            assertEquals("PAYING", PaymentTestSupport.paymentStatus(jdbc, paymentNo));
            assertEquals("INITIATED", scalarString("""
                    SELECT channel_status FROM pay_payments WHERE payment_no = ?
                    """, paymentNo));
            assertEquals(channelPaymentNo, scalarString("""
                    SELECT channel_payment_no FROM pay_payments WHERE payment_no = ?
                    """, paymentNo));
            assertEquals(OrderStatus.PENDING_PAYMENT, orders.get(orderId).status());
            assertEquals(0L, scalar("""
                    SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?
                    """, paymentNo));
        } finally {
            MOCKPAY.startAgain();
        }

        String confirmed = mvc.perform(post("/api/payments/" + paymentNo + "/mock-confirm")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.channelStatus").value("PAID"))
                .andExpect(jsonPath("$.channelPaymentNo").value(channelPaymentNo))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String externalTxnId = JsonPath.read(confirmed, "$.externalTxnId");
        assertTrue(externalTxnId.startsWith("MPTXN-"));
        assertEquals("PAID", JsonPath.read(channelApi.getPayment(channelPaymentNo).body(),
                "$.status"));
        awaitInboxProcessed(paymentNo, externalTxnId);
        awaitFulfilled(orderId);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(350));
        mvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FULFILLED"))
                .andExpect(jsonPath("$.payments[0].channelStatus").value("PAID"));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    private void assertPaymentUnknown(String paymentNo) {
        assertEquals("INITIATED", PaymentTestSupport.paymentStatus(jdbc, paymentNo));
        assertEquals("UNKNOWN", scalarString("""
                SELECT channel_status FROM pay_payments WHERE payment_no = ?
                """, paymentNo));
        assertNull(scalarString("""
                SELECT channel_payment_no FROM pay_payments WHERE payment_no = ?
                """, paymentNo));
        assertNotNull(scalarString("""
                SELECT last_channel_sync_at FROM pay_payments WHERE payment_no = ?
                """, paymentNo));
    }

    private void awaitInboxProcessed(String paymentNo, String externalTxnId) {
        PaymentTestSupport.awaitInbox("callback (" + paymentNo + "," + externalTxnId
                        + ") processed", inboxWorker,
                () -> "PROCESSED".equals(
                        PaymentTestSupport.inboxStatus(jdbc, paymentNo, externalTxnId)));
    }

    private void awaitFulfilled(long orderId) {
        PaymentTestSupport.await("order " + orderId + " fulfilled", () -> {
            fulfillment.runOnce();
            return orders.get(orderId).status() == OrderStatus.FULFILLED;
        });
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
            accounts.register("mpdownadmin", "Password123", "mpdownadmin");
        } catch (RuntimeException ignored) {
        }
        jdbc.update("UPDATE acct_users SET role = 'ADMIN' WHERE username = 'mpdownadmin'");
        return login("mpdownadmin");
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
