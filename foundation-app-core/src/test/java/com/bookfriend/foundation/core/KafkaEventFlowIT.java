package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.common.outbox.OutboxEvent;
import com.bookfriend.foundation.core.mq.OutboxRelayService;
import com.bookfriend.foundation.core.mq.TradeEventPublisher;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.wallet.persistence.TokenLedgerMapper;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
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
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class KafkaEventFlowIT {

    static final Path UPLOAD_DIR;
    static final String TOPIC = "bookfriend.events.it" + System.nanoTime();
    static final String GROUP = "bookfriend-core-it" + System.nanoTime();

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-kafka-uploads-");
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(
            DockerImageName.parse("apache/kafka:4.4.0"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestSupport.register(registry);
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("bookfriend.uploads.dir", UPLOAD_DIR::toString);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.kafka.listener.auto-startup", () -> "true");
        registry.add("spring.kafka.consumer.auto-offset-reset", () -> "earliest");
        registry.add("bookfriend.mq.enabled", () -> "true");
        registry.add("bookfriend.mq.topic", () -> TOPIC);
        registry.add("bookfriend.mq.consumer-group", () -> GROUP);
        registry.add("bookfriend.mq.relay-poll-ms", () -> "3600000");
        registry.add("bookfriend.mq.fallback-age-seconds", () -> "60");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ProductService products;

    @Autowired
    private OrderService orders;

    @Autowired
    private OutboxRelayService relay;

    @Autowired
    private TradeEventPublisher publisher;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TokenLedgerMapper tokenLedger;

    @Autowired
    private Clock clock;

    @Test
    void relayPublishesAndConsumerFulfillsIdempotently() throws Exception {
        String user = register("mquser");
        Product pack = products.create("mq-pack", "消息包", 400, 40);
        String created = postJson("/api/orders", user, "mq-order-1",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long orderId = number(created, "$.id");
        postJson("/api/orders/" + orderId + "/payments", user, "mq-pay-1", "");
        assertEquals("PAID", orders.get(orderId).status().name());

        assertTrue(relay.runOnce() >= 1);
        awaitOrderStatus(user, orderId, "FULFILLED");
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCredits").value(400));
        long eventId = jdbc.queryForObject(
                "SELECT id FROM common_outbox WHERE event_type = 'order.paid' ORDER BY id LIMIT 1",
                Long.class);
        assertEquals("PUBLISHED", jdbc.queryForObject(
                "SELECT status FROM common_outbox WHERE id = ?", String.class, eventId));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM common_consumed_events WHERE consumer_group = ? AND event_id = ?",
                Integer.class, GROUP, eventId));
        assertEquals(0L, tokenLedger.imbalance());

        OutboxEvent duplicate = new OutboxEvent(eventId, "order", orderId, "order.paid",
                "{\"orderId\":" + orderId + "}", "PUBLISHED", 0, null,
                LocalDateTime.now(clock));
        publisher.publish(duplicate);
        for (int attempt = 0; attempt < 50; attempt++) {
            double count = metrics.counter("mq_events_consumed_total",
                    "event_type", "order.paid", "result", "duplicate").count();
            if (count >= 1) {
                break;
            }
            Thread.sleep(100);
        }
        assertTrue(metrics.counter("mq_events_consumed_total",
                "event_type", "order.paid", "result", "duplicate").count() >= 1);
        mvc.perform(get("/api/wallet").header("Authorization", "Bearer " + user))
                .andExpect(jsonPath("$.availableCredits").value(400));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM common_consumed_events WHERE consumer_group = ? AND event_id = ?",
                Integer.class, GROUP, eventId));

        String second = postJson("/api/orders", user, "mq-order-2",
                "{\"productId\":" + pack.id() + ",\"quantity\":1}");
        long secondId = number(second, "$.id");
        mvc.perform(post("/api/orders/" + secondId + "/cancel")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        assertTrue(relay.runOnce() >= 1);
        long closedEventId = jdbc.queryForObject(
                "SELECT id FROM common_outbox WHERE event_type = 'order.closed' ORDER BY id DESC LIMIT 1",
                Long.class);
        for (int attempt = 0; attempt < 50; attempt++) {
            Integer consumed = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM common_consumed_events WHERE consumer_group = ? AND event_id = ?",
                    Integer.class, GROUP, closedEventId);
            if (consumed != null && consumed == 1) {
                break;
            }
            Thread.sleep(100);
        }
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM common_consumed_events WHERE consumer_group = ? AND event_id = ?",
                Integer.class, GROUP, closedEventId));
    }

    private void awaitOrderStatus(String token, long orderId, String expected) throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            String body = mvc.perform(get("/api/orders/" + orderId)
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            if (expected.equals(JsonPath.read(body, "$.status"))) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("order not " + expected + ": " + orderId);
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
