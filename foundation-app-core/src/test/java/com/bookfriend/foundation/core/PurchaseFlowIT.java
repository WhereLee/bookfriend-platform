package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.common.audit.AuditMapper;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderExceptions;
import com.bookfriend.foundation.order.service.OrderService;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class PurchaseFlowIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-uploads-");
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
