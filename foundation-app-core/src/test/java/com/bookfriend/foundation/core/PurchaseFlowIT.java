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
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.service.FulfillmentService;
import com.bookfriend.foundation.wallet.persistence.PayLedgerMapper;
import com.bookfriend.foundation.wallet.persistence.TokenLedgerMapper;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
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
        mvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + alice))
                .andExpect(jsonPath("$.status").value("REFUNDED"));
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
