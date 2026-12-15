package com.bookfriend.foundation.mockpay;

import static com.bookfriend.foundation.mockpay.support.MockPayItSupport.await;
import static com.bookfriend.foundation.mockpay.support.MockPayItSupport.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.mockpay.support.ChannelTime;
import com.bookfriend.foundation.mockpay.support.MockPayItSupport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@EnabledIf("com.bookfriend.foundation.mockpay.support.MockPayItSupport#dockerOrExternalAvailable")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MockPayChannelFlowIT {

    private static final String API_SECRET = "it-channel-secret-0123456789abcdef";
    private static final String CALLBACK_SECRET = "it-callback-secret-0123456789abcdef";
    private static final String CALLBACK_PATH = PaymentChannelProtocol.CALLBACK_PATH;
    private static final String PAY_URL_BASE = "http://mock-payment:8091";
    private static final String RESET_CONTROL = "{\"callbackDelayMillis\":0,\"duplicateCallbacks\":0,"
            + "\"failCallbackAttempts\":0,\"autoCompleteRefunds\":true,"
            + "\"refundCompletionDelayMillis\":150,\"nextRefundOutcome\":null,"
            + "\"deliveryEnabled\":true}";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern DEAD_GAUGE =
            Pattern.compile("mockpay_callback_delivery_dead\\s+([0-9.]+)");

    private static HttpServer callbackServer;
    private static ExecutorService callbackExecutor;
    private static int callbackPort;
    private static final List<ReceivedCallback> RECEIVED = new CopyOnWriteArrayList<>();
    private static final AtomicInteger RESPONSE_STATUS = new AtomicInteger(200);
    private static final AtomicInteger FAIL_NEXT = new AtomicInteger(0);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        MockPayItSupport.register(registry);
        registry.add("bookfriend.channel.api-secret", () -> API_SECRET);
        registry.add("bookfriend.channel.callback-secret", () -> CALLBACK_SECRET);
        registry.add("bookfriend.channel.test-mode", () -> "true");
        registry.add("bookfriend.channel.pay-url-base", () -> PAY_URL_BASE);
        registry.add("bookfriend.channel.callback.poll-ms", () -> "25");
        registry.add("bookfriend.channel.callback.batch-size", () -> "50");
        registry.add("bookfriend.channel.callback.lease-seconds", () -> "2");
        registry.add("bookfriend.channel.callback.max-attempts", () -> "3");
        registry.add("bookfriend.channel.callback.retry-base-ms", () -> "100");
        registry.add("bookfriend.channel.callback.retry-max-ms", () -> "250");
        registry.add("bookfriend.channel.callback.connect-timeout-ms", () -> "1000");
        registry.add("bookfriend.channel.callback.read-timeout-ms", () -> "1000");
        registry.add("bookfriend.channel.refund.completion-delay-ms", () -> "150");
        registry.add("bookfriend.channel.refund.completion-poll-ms", () -> "25");
        registry.add("bookfriend.channel.payment.expire-poll-ms", () -> "50");
        registry.add("bookfriend.channel.metrics-poll-ms", () -> "50");
        registry.add("bookfriend.channel.nonce.cleanup-poll-ms", () -> "60000");
        registry.add("bookfriend.scheduling.pool-size", () -> "6");
        registry.add("bookfriend.scheduling.await-termination-seconds", () -> "1");
        registry.add("spring.lifecycle.timeout-per-shutdown-phase", () -> "1s");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeAll
    static void startCallbackReceiver() throws IOException {
        callbackServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        callbackServer.createContext(CALLBACK_PATH, MockPayChannelFlowIT::handleCallback);
        callbackExecutor = Executors.newFixedThreadPool(4);
        callbackServer.setExecutor(callbackExecutor);
        callbackServer.start();
        callbackPort = callbackServer.getAddress().getPort();
    }

    @AfterAll
    static void stopCallbackReceiver() {
        if (callbackServer != null) {
            callbackServer.stop(0);
        }
        if (callbackExecutor != null) {
            callbackExecutor.shutdownNow();
        }
    }

    @BeforeEach
    void resetState() throws Exception {
        RECEIVED.clear();
        RESPONSE_STATUS.set(200);
        FAIL_NEXT.set(0);
        postControl(RESET_CONTROL);
    }

    @AfterEach
    void cleanupState() {
        RESPONSE_STATUS.set(200);
        FAIL_NEXT.set(0);
        try {
            postControl(RESET_CONTROL);
        } catch (Exception ignored) {
        }
    }

    private static void handleCallback(HttpExchange exchange) throws IOException {
        try {
            byte[] payload = exchange.getRequestBody().readAllBytes();
            Map<String, String> headers = new HashMap<>();
            exchange.getRequestHeaders().forEach((name, values) -> {
                if (values != null && !values.isEmpty()) {
                    headers.put(name.toLowerCase(Locale.ROOT), values.get(0));
                }
            });
            int status = nextResponseStatus();
            RECEIVED.add(new ReceivedCallback(headers, new String(payload, StandardCharsets.UTF_8),
                    status, Instant.now()));
            byte[] response = "{\"accepted\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        } finally {
            exchange.close();
        }
    }

    private static int nextResponseStatus() {
        while (true) {
            int remaining = FAIL_NEXT.get();
            if (remaining <= 0) {
                return RESPONSE_STATUS.get();
            }
            if (FAIL_NEXT.compareAndSet(remaining, remaining - 1)) {
                return 500;
            }
        }
    }

    @Test
    void createPaymentIsIdempotentAndRejectsConflicts() throws Exception {
        String merchantNo = unique("PAY");
        String expireAt = expireAtFuture();
        String createBody = createPaymentBody(merchantNo, 1200L, notifyUrl(), expireAt);

        JsonNode created = body(mvc.perform(signedPost("/channel/payments", createBody))
                .andExpect(status().isCreated()).andReturn());
        String channelNo = created.path("channelPaymentNo").asString();
        assertThat(channelNo).startsWith("MPAY-");
        assertThat(created.path("merchantPaymentNo").asString()).isEqualTo(merchantNo);
        assertThat(created.path("amountCents").asLong()).isEqualTo(1200L);
        assertThat(created.path("status").asString()).isEqualTo("INITIATED");
        assertThat(created.path("payUrl").asString())
                .isEqualTo(PAY_URL_BASE + "/mockpay/cashier/" + channelNo);
        assertThat(created.path("expireAt").asString()).isEqualTo(expireAt);
        assertThat(created.path("externalTxnId").isNull()).isTrue();
        assertThat(created.path("paidAt").isNull()).isTrue();
        assertThat(created.path("failReason").isNull()).isTrue();
        assertThat(created.path("createdAt").asString()).isNotBlank();
        assertThat(created.path("updatedAt").asString()).isNotBlank();

        JsonNode replay = body(mvc.perform(signedPost("/channel/payments", createBody))
                .andExpect(status().isOk()).andReturn());
        assertThat(replay.path("channelPaymentNo").asString()).isEqualTo(channelNo);
        assertThat(replay.path("createdAt").asString())
                .isEqualTo(created.path("createdAt").asString());

        assertApiError(mvc.perform(signedPost("/channel/payments",
                createPaymentBody(merchantNo, 1300L, notifyUrl(), expireAt))), 409,
                "IDEMPOTENCY_CONFLICT");
        String otherExpire = LocalDateTime.parse(expireAt).plusMinutes(1)
                .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        assertApiError(mvc.perform(signedPost("/channel/payments",
                createPaymentBody(merchantNo, 1200L, notifyUrl(), otherExpire))), 409,
                "IDEMPOTENCY_CONFLICT");
        assertApiError(mvc.perform(signedPost("/channel/payments",
                createPaymentBody(merchantNo, 1200L, notifyUrl() + "?x=1", expireAt))), 409,
                "IDEMPOTENCY_CONFLICT");

        JsonNode fetched = getJson("/channel/payments/" + channelNo);
        assertThat(fetched.path("channelPaymentNo").asString()).isEqualTo(channelNo);
        JsonNode byMerchant = getJson("/channel/payments/by-merchant/" + merchantNo);
        assertThat(byMerchant.path("channelPaymentNo").asString()).isEqualTo(channelNo);
        assertApiError(mvc.perform(signedGet("/channel/payments/MPAY-missing")), 404,
                "NOT_FOUND");
        assertApiError(mvc.perform(signedGet("/channel/payments/by-merchant/PAY-missing")), 404,
                "NOT_FOUND");

        assertApiError(mvc.perform(signedPost("/channel/payments",
                createPaymentBody(unique("PAY"), 0L, notifyUrl(), expireAt))), 400,
                "VALIDATION_FAILED");
        assertApiError(mvc.perform(signedPost("/channel/payments",
                createPaymentBody(unique("PAY"), 100L, "ftp://host/callback", expireAt))), 400,
                "VALIDATION_FAILED");
        assertApiError(mvc.perform(signedPost("/channel/payments", "{not-json")), 400,
                "BAD_REQUEST");
        assertThat(paymentRow(merchantNo).status()).isEqualTo("INITIATED");
        assertThat(paymentRow(merchantNo).version()).isZero();
    }

    @Test
    void confirmSuccessDeliversSignedCallbackAndIsIdempotent() throws Exception {
        String merchantNo = unique("PAY");
        JsonNode created = createPayment(merchantNo, 1500L);
        String channelNo = created.path("channelPaymentNo").asString();

        JsonNode paid = body(mvc.perform(signedPost(
                        "/channel/payments/" + channelNo + "/confirm", confirmBody("SUCCESS", null)))
                .andExpect(status().isOk()).andReturn());
        assertThat(paid.path("status").asString()).isEqualTo("PAID");
        String txn = paid.path("externalTxnId").asString();
        assertThat(txn).startsWith("MPTXN-");
        assertThat(paid.path("paidAt").isNull()).isFalse();
        assertThat(paid.path("failReason").isNull()).isTrue();
        assertThat(paid.path("payUrl").asString()).isEqualTo(created.path("payUrl").asString());

        List<ReceivedCallback> received = awaitCallbacks(merchantNo, 1);
        assertThat(received).hasSize(1);
        ReceivedCallback callback = received.get(0);
        JsonNode event = assertValidCallback(callback);
        assertThat(event.path("eventType").asString()).isEqualTo("PAYMENT_SUCCEEDED");
        assertThat(event.path("paymentNo").asString()).isEqualTo(merchantNo);
        assertThat(event.path("externalTxnId").asString()).isEqualTo(txn);
        assertThat(event.path("amountCents").asLong()).isEqualTo(1500L);
        assertThat(event.path("status").asString()).isEqualTo("SUCCESS");
        assertThat(event.path("reason").isNull()).isTrue();
        assertThat(event.path("eventId").asString()).hasSize(38);
        assertThat(event.path("occurredAt").asString()).isEqualTo(
                ChannelTime.utcMillis(LocalDateTime.parse(paid.path("paidAt").asString())));

        await("single DELIVERED delivery row",
                () -> deliveries(merchantNo).size() == 1
                        && "DELIVERED".equals(deliveries(merchantNo).get(0).status()));
        DeliveryRow row = deliveries(merchantNo).get(0);
        assertThat(row.attemptCount()).isEqualTo(1);
        assertThat(row.signature()).isNotBlank();
        assertThat(row.payloadSha256())
                .isEqualTo(PaymentChannelProtocol.sha256Hex(callback.bodyBytes()));
        assertThat(row.lastError()).isNull();
        assertThat(row.deliveredAt()).isNotNull();
        assertThat(row.leaseOwner()).isNull();
        assertThat(row.lockedUntil()).isNull();
        assertThat(row.eventId()).isEqualTo(event.path("eventId").asString());
        PaymentRow payment = paymentRow(merchantNo);
        assertThat(payment.status()).isEqualTo("PAID");
        assertThat(payment.externalTxnId()).isEqualTo(txn);
        assertThat(payment.paidAt()).isNotNull();
        assertThat(payment.failReason()).isNull();

        JsonNode again = body(mvc.perform(signedPost(
                        "/channel/payments/" + channelNo + "/confirm", confirmBody("SUCCESS", null)))
                .andExpect(status().isOk()).andReturn());
        assertThat(again.path("status").asString()).isEqualTo("PAID");
        assertThat(again.path("externalTxnId").asString()).isEqualTo(txn);
        assertThat(deliveryCount(merchantNo)).isEqualTo(1);
        assertThat(receivedFor(merchantNo)).hasSize(1);

        assertApiError(mvc.perform(signedPost(
                        "/channel/payments/" + channelNo + "/confirm", confirmBody("FAILED", "x"))),
                409, "STATE_CONFLICT");
        assertThat(paymentRow(merchantNo).status()).isEqualTo("PAID");
        assertThat(deliveryCount(merchantNo)).isEqualTo(1);
    }

    @Test
    void confirmFailureThenLateSuccessDeliversBothCallbacksInOrder() throws Exception {
        String merchantNo = unique("PAY");
        JsonNode created = createPayment(merchantNo, 900L);
        String channelNo = created.path("channelPaymentNo").asString();

        JsonNode failed = body(mvc.perform(signedPost(
                        "/channel/payments/" + channelNo + "/confirm",
                        confirmBody("FAILED", "余额不足")))
                .andExpect(status().isOk()).andReturn());
        assertThat(failed.path("status").asString()).isEqualTo("FAILED");
        String failTxn = failed.path("externalTxnId").asString();
        assertThat(failTxn).startsWith("MPFAIL-");
        assertThat(failed.path("failReason").asString()).isEqualTo("余额不足");
        assertThat(failed.path("paidAt").isNull()).isTrue();

        List<ReceivedCallback> firstBatch = awaitCallbacks(merchantNo, 1);
        assertThat(firstBatch).hasSize(1);
        JsonNode failedEvent = assertValidCallback(firstBatch.get(0));
        assertThat(failedEvent.path("eventType").asString()).isEqualTo("PAYMENT_FAILED");
        assertThat(failedEvent.path("status").asString()).isEqualTo("FAILED");
        assertThat(failedEvent.path("reason").asString()).isEqualTo("余额不足");
        assertThat(failedEvent.path("externalTxnId").asString()).isEqualTo(failTxn);
        assertThat(failedEvent.path("paymentNo").asString()).isEqualTo(merchantNo);

        JsonNode failedAgain = body(mvc.perform(signedPost(
                        "/channel/payments/" + channelNo + "/confirm",
                        confirmBody("FAILED", "再次失败")))
                .andExpect(status().isOk()).andReturn());
        assertThat(failedAgain.path("status").asString()).isEqualTo("FAILED");
        assertThat(failedAgain.path("failReason").asString()).isEqualTo("余额不足");
        assertThat(deliveryCount(merchantNo)).isEqualTo(1);
        assertThat(receivedFor(merchantNo)).hasSize(1);

        JsonNode latePaid = body(mvc.perform(signedPost(
                        "/channel/payments/" + channelNo + "/confirm",
                        confirmBody("SUCCESS", null)))
                .andExpect(status().isOk()).andReturn());
        assertThat(latePaid.path("status").asString()).isEqualTo("PAID");
        String lateTxn = latePaid.path("externalTxnId").asString();
        assertThat(lateTxn).startsWith("MPTXN-").isNotEqualTo(failTxn);
        assertThat(latePaid.path("failReason").isNull()).isTrue();
        assertThat(latePaid.path("paidAt").isNull()).isFalse();

        List<ReceivedCallback> all = awaitCallbacks(merchantNo, 2);
        assertThat(all).hasSize(2);
        JsonNode lateEvent = assertValidCallback(all.get(1));
        assertThat(lateEvent.path("eventType").asString()).isEqualTo("PAYMENT_SUCCEEDED");
        assertThat(lateEvent.path("status").asString()).isEqualTo("SUCCESS");
        assertThat(lateEvent.path("externalTxnId").asString()).isEqualTo(lateTxn);
        assertThat(lateEvent.path("reason").isNull()).isTrue();
        assertThat(eventNonce(all.get(0))).isNotEqualTo(eventNonce(all.get(1)));
        assertThat(eventId(all.get(0))).isNotEqualTo(eventId(all.get(1)));

        PaymentRow row = paymentRow(merchantNo);
        assertThat(row.status()).isEqualTo("PAID");
        assertThat(row.externalTxnId()).isEqualTo(lateTxn);
        assertThat(row.failReason()).isNull();
        assertThat(deliveryCount(merchantNo)).isEqualTo(2);
    }

    @Test
    void lateSuccessAfterExpiryPaysAndDeliversSuccessCallback() throws Exception {
        String merchantNo = unique("PAY");
        String expireAt = LocalDateTime.now(Clock.systemUTC()).minusSeconds(5)
                .truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        JsonNode created = createPayment(merchantNo, 700L, expireAt);
        String channelNo = created.path("channelPaymentNo").asString();
        assertThat(created.path("status").asString()).isEqualTo("INITIATED");

        await("payment expired", () -> paymentRow(merchantNo) != null
                && "EXPIRED".equals(paymentRow(merchantNo).status()));
        assertThat(paymentRow(merchantNo).externalTxnId()).isNull();
        assertThat(paymentRow(merchantNo).paidAt()).isNull();
        assertThat(deliveryCount(merchantNo)).isZero();
        assertThat(receivedFor(merchantNo)).isEmpty();

        JsonNode paid = body(mvc.perform(signedPost(
                        "/channel/payments/" + channelNo + "/confirm", confirmBody("SUCCESS", null)))
                .andExpect(status().isOk()).andReturn());
        assertThat(paid.path("status").asString()).isEqualTo("PAID");
        assertThat(paid.path("externalTxnId").asString()).startsWith("MPTXN-");
        assertThat(paid.path("paidAt").isNull()).isFalse();
        List<ReceivedCallback> received = awaitCallbacks(merchantNo, 1);
        assertThat(received).hasSize(1);
        JsonNode event = assertValidCallback(received.get(0));
        assertThat(event.path("eventType").asString()).isEqualTo("PAYMENT_SUCCEEDED");
        assertThat(event.path("paymentNo").asString()).isEqualTo(merchantNo);
        assertThat(event.path("externalTxnId").asString())
                .isEqualTo(paid.path("externalTxnId").asString());
        assertThat(paymentRow(merchantNo).status()).isEqualTo("PAID");
        assertThat(paymentRow(merchantNo).paidAt()).isNotNull();
    }

    @Test
    void delayedCallbackRespectsConfiguredDelay() throws Exception {
        postControl("{\"callbackDelayMillis\":800}");
        String merchantNo = unique("PAY");
        String channelNo = createPayment(merchantNo, 500L).path("channelPaymentNo").asString();
        mvc.perform(signedPost("/channel/payments/" + channelNo + "/confirm",
                confirmBody("SUCCESS", null))).andExpect(status().isOk());

        List<DeliveryRow> rows = deliveries(merchantNo);
        assertThat(rows).hasSize(1);
        DeliveryRow pending = rows.get(0);
        assertThat(pending.status()).isEqualTo("NEW");
        assertThat(pending.attemptCount()).isZero();
        assertThat(Duration.between(pending.createdAt(), pending.nextAttemptAt()).toMillis())
                .isGreaterThanOrEqualTo(700L);
        assertThat(receivedFor(merchantNo)).isEmpty();

        List<ReceivedCallback> received = awaitCallbacks(merchantNo, 1);
        assertThat(received).hasSize(1);
        assertValidCallback(received.get(0));
        await("delayed callback finally delivered", () -> deliveries(merchantNo).size() == 1
                && "DELIVERED".equals(deliveries(merchantNo).get(0).status()));
        assertThat(deliveries(merchantNo).get(0).attemptCount()).isEqualTo(1);
    }

    @Test
    void duplicateCallbacksAreDeliveredIndependentlyWithFreshNonces() throws Exception {
        postControl("{\"duplicateCallbacks\":1,\"failCallbackAttempts\":1}");
        String merchantNo = unique("PAY");
        String channelNo = createPayment(merchantNo, 600L).path("channelPaymentNo").asString();
        mvc.perform(signedPost("/channel/payments/" + channelNo + "/confirm",
                confirmBody("SUCCESS", null))).andExpect(status().isOk());

        await("both duplicate deliveries eventually DELIVERED", () -> deliveries(merchantNo).size() == 2
                && deliveries(merchantNo).stream().allMatch(row -> "DELIVERED".equals(row.status())));
        List<DeliveryRow> rows = deliveries(merchantNo);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).eventId()).isEqualTo(rows.get(1).eventId());
        assertThat(rows.get(0).payloadSha256()).isEqualTo(rows.get(1).payloadSha256());
        assertThat(rows.get(0).attemptCount()).isEqualTo(2);
        assertThat(rows.get(1).attemptCount()).isEqualTo(1);
        assertThat(rows.get(0).lastError()).isNull();
        assertThat(rows.get(1).lastError()).isNull();

        List<ReceivedCallback> received = awaitCallbacks(merchantNo, 2);
        assertThat(received).hasSize(2);
        JsonNode first = assertValidCallback(received.get(0));
        JsonNode second = assertValidCallback(received.get(1));
        assertThat(first.path("eventId").asString()).isEqualTo(second.path("eventId").asString());
        assertThat(received.get(0).body()).isEqualTo(received.get(1).body());
        assertThat(eventNonce(received.get(0))).isNotEqualTo(eventNonce(received.get(1)));
        assertThat(received.get(0).header(PaymentChannelProtocol.SIG_HEADER))
                .isNotEqualTo(received.get(1).header(PaymentChannelProtocol.SIG_HEADER));
        assertThat(received).extracting(ReceivedCallback::responseStatus).containsOnly(200);
    }

    @Test
    void forcedCallbackFailuresRetryWithoutHttpThenDeliver() throws Exception {
        postControl("{\"failCallbackAttempts\":2}");
        String merchantNo = unique("PAY");
        String channelNo = createPayment(merchantNo, 550L).path("channelPaymentNo").asString();
        mvc.perform(signedPost("/channel/payments/" + channelNo + "/confirm",
                confirmBody("SUCCESS", null))).andExpect(status().isOk());

        List<ReceivedCallback> received = awaitCallbacks(merchantNo, 1);
        assertThat(received).hasSize(1);
        assertValidCallback(received.get(0));
        await("delivered after two forced failures", () -> deliveries(merchantNo).size() == 1
                && "DELIVERED".equals(deliveries(merchantNo).get(0).status()));
        DeliveryRow row = deliveries(merchantNo).get(0);
        assertThat(row.attemptCount()).isEqualTo(3);
        assertThat(row.lastError()).isNull();
        assertThat(row.deliveredAt()).isNotNull();
        assertThat(receivedFor(merchantNo)).hasSize(1);
        assertThat(getControl().path("failCallbackAttempts").asInt()).isZero();
    }

    @Test
    void receiver5xxRetriesWithBackoffThenDeliversAndExposesMetrics() throws Exception {
        FAIL_NEXT.set(2);
        String merchantNo = unique("PAY");
        String channelNo = createPayment(merchantNo, 650L).path("channelPaymentNo").asString();
        mvc.perform(signedPost("/channel/payments/" + channelNo + "/confirm",
                confirmBody("SUCCESS", null))).andExpect(status().isOk());

        List<ReceivedCallback> received = awaitCallbacks(merchantNo, 3);
        assertThat(received).hasSize(3);
        assertThat(received).extracting(ReceivedCallback::responseStatus)
                .containsExactly(500, 500, 200);
        for (ReceivedCallback callback : received) {
            assertValidCallback(callback);
        }
        assertThat(received.get(0).body()).isEqualTo(received.get(2).body());
        assertThat(eventNonce(received.get(0))).isNotEqualTo(eventNonce(received.get(1)));
        assertThat(eventNonce(received.get(1))).isNotEqualTo(eventNonce(received.get(2)));
        await("delivered after receiver 5xx",
                () -> deliveries(merchantNo).size() == 1
                        && "DELIVERED".equals(deliveries(merchantNo).get(0).status()));
        DeliveryRow row = deliveries(merchantNo).get(0);
        assertThat(row.attemptCount()).isEqualTo(3);
        assertThat(row.lastError()).isNull();
        assertThat(row.eventId()).isEqualTo(eventId(received.get(0)));

        await("metrics exposed", () -> {
            String metrics = prometheus();
            return metrics.contains("mockpay_callback_delivery_total")
                    && metrics.contains("result=\"delivered\"")
                    && metrics.contains("result=\"retry\"");
        });
        String metrics = prometheus();
        assertThat(metrics).contains("mockpay_callback_delivery_pending");
        assertThat(metrics).contains("mockpay_callback_delivery_dead");
        assertThat(metrics).contains("mockpay_payment_total");
    }

    @Test
    void permanentReceiverFailureEndsInDeadAfterMaxAttempts() throws Exception {
        RESPONSE_STATUS.set(500);
        String merchantNo = unique("PAY");
        String channelNo = createPayment(merchantNo, 750L).path("channelPaymentNo").asString();
        mvc.perform(signedPost("/channel/payments/" + channelNo + "/confirm",
                confirmBody("SUCCESS", null))).andExpect(status().isOk());

        await("delivery DEAD", () -> deliveries(merchantNo).size() == 1
                && "DEAD".equals(deliveries(merchantNo).get(0).status()));
        DeliveryRow row = deliveries(merchantNo).get(0);
        assertThat(row.attemptCount()).isEqualTo(3);
        assertThat(row.lastError()).startsWith("HTTP_500");
        assertThat(row.deliveredAt()).isNull();
        assertThat(row.leaseOwner()).isNull();
        assertThat(row.lockedUntil()).isNull();
        assertThat(receivedFor(merchantNo)).hasSize(3);
        Thread.sleep(350);
        assertThat(receivedFor(merchantNo)).hasSize(3);

        JsonNode recon = getJson("/channel/recon/callbacks?afterId=0&limit=200");
        JsonNode matching = null;
        for (JsonNode item : recon.path("items")) {
            if (merchantNo.equals(item.path("paymentNo").asString())) {
                matching = item;
            }
        }
        assertThat(matching).isNotNull();
        assertThat(matching.path("status").asString()).isEqualTo("DEAD");
        assertThat(matching.path("attemptCount").asInt()).isEqualTo(3);
        assertThat(matching.path("deliveredAt").isNull()).isTrue();

        await("dead counter and gauge exposed", () -> {
            String metrics = prometheus();
            Matcher matcher = DEAD_GAUGE.matcher(metrics);
            return matcher.find() && Double.parseDouble(matcher.group(1)) >= 1.0
                    && metrics.contains("result=\"dead\"");
        });
    }

    @Test
    void deliveryDisabledPausesWorkerUntilReenabled() throws Exception {
        postControl("{\"deliveryEnabled\":false}");
        String merchantNo = unique("PAY");
        String channelNo = createPayment(merchantNo, 450L).path("channelPaymentNo").asString();
        mvc.perform(signedPost("/channel/payments/" + channelNo + "/confirm",
                confirmBody("SUCCESS", null))).andExpect(status().isOk());

        List<DeliveryRow> rows = deliveries(merchantNo);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).status()).isEqualTo("NEW");
        assertThat(rows.get(0).attemptCount()).isZero();
        Thread.sleep(250);
        assertThat(deliveries(merchantNo).get(0).status()).isEqualTo("NEW");
        assertThat(deliveries(merchantNo).get(0).attemptCount()).isZero();
        assertThat(receivedFor(merchantNo)).isEmpty();

        postControl("{\"deliveryEnabled\":true}");
        List<ReceivedCallback> received = awaitCallbacks(merchantNo, 1);
        assertThat(received).hasSize(1);
        assertValidCallback(received.get(0));
        await("delivered after re-enable", () -> deliveries(merchantNo).size() == 1
                && "DELIVERED".equals(deliveries(merchantNo).get(0).status()));
        assertThat(deliveries(merchantNo).get(0).attemptCount()).isEqualTo(1);
    }

    @Test
    void expiredLeaseIsRecoveredAndDelivered() throws Exception {
        postControl("{\"deliveryEnabled\":false}");
        String merchantNo = unique("PAY");
        String channelNo = createPayment(merchantNo, 850L).path("channelPaymentNo").asString();
        mvc.perform(signedPost("/channel/payments/" + channelNo + "/confirm",
                confirmBody("SUCCESS", null))).andExpect(status().isOk());
        DeliveryRow pending = deliveries(merchantNo).get(0);
        assertThat(pending.status()).isEqualTo("NEW");
        jdbc.update("""
                UPDATE mp_callback_deliveries
                   SET status = 'PROCESSING', attempt_count = 1, lease_owner = 'crashed-worker',
                       locked_until = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 5 SECOND),
                       updated_at = UTC_TIMESTAMP(3)
                 WHERE id = ?
                """, pending.id());

        postControl("{\"deliveryEnabled\":true}");
        List<ReceivedCallback> received = awaitCallbacks(merchantNo, 1);
        assertThat(received).hasSize(1);
        assertValidCallback(received.get(0));
        await("lease recovery delivered", () -> deliveries(merchantNo).size() == 1
                && "DELIVERED".equals(deliveries(merchantNo).get(0).status()));
        DeliveryRow recovered = deliveries(merchantNo).get(0);
        assertThat(recovered.attemptCount()).isEqualTo(2);
        assertThat(recovered.leaseOwner()).isNull();
        assertThat(recovered.lockedUntil()).isNull();
        assertThat(recovered.deliveredAt()).isNotNull();
    }

    @Test
    void expiredLeaseWithExhaustedAttemptsBecomesDeadWithoutHttp() throws Exception {
        postControl("{\"deliveryEnabled\":false}");
        String merchantNo = unique("PAY");
        String channelNo = createPayment(merchantNo, 860L).path("channelPaymentNo").asString();
        mvc.perform(signedPost("/channel/payments/" + channelNo + "/confirm",
                confirmBody("SUCCESS", null))).andExpect(status().isOk());
        DeliveryRow pending = deliveries(merchantNo).get(0);
        jdbc.update("""
                UPDATE mp_callback_deliveries
                   SET status = 'PROCESSING', attempt_count = 3, lease_owner = 'crashed-worker',
                       locked_until = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 5 SECOND),
                       updated_at = UTC_TIMESTAMP(3)
                 WHERE id = ?
                """, pending.id());

        postControl("{\"deliveryEnabled\":true}");
        await("exhausted lease marked DEAD", () -> deliveries(merchantNo).size() == 1
                && "DEAD".equals(deliveries(merchantNo).get(0).status()));
        DeliveryRow dead = deliveries(merchantNo).get(0);
        assertThat(dead.attemptCount()).isEqualTo(3);
        assertThat(dead.lastError()).isEqualTo("MAX_ATTEMPTS_EXCEEDED");
        assertThat(dead.leaseOwner()).isNull();
        assertThat(dead.lockedUntil()).isNull();
        Thread.sleep(200);
        assertThat(receivedFor(merchantNo)).isEmpty();
    }

    @Test
    void refundAutoCompletesToSucceededAndIsIdempotent() throws Exception {
        String channelNo = paidPayment(1000L);
        String merchantRefundNo = unique("REF");
        String refundJson = refundBody(merchantRefundNo, channelNo, 300L, "用户申请");
        JsonNode created = body(mvc.perform(signedPost("/channel/refunds", refundJson))
                .andExpect(status().isCreated()).andReturn());
        String channelRefundNo = created.path("channelRefundNo").asString();
        assertThat(channelRefundNo).startsWith("MREF-");
        assertThat(created.path("merchantRefundNo").asString()).isEqualTo(merchantRefundNo);
        assertThat(created.path("channelPaymentNo").asString()).isEqualTo(channelNo);
        assertThat(created.path("amountCents").asLong()).isEqualTo(300L);
        assertThat(created.path("status").asString()).isEqualTo("PROCESSING");
        assertThat(created.path("failReason").isNull()).isTrue();
        assertThat(created.path("completedAt").isNull()).isTrue();
        assertThat(created.path("createdAt").asString()).isNotBlank();
        assertThat(created.path("updatedAt").asString()).isNotBlank();

        JsonNode replay = body(mvc.perform(signedPost("/channel/refunds", refundJson))
                .andExpect(status().isOk()).andReturn());
        assertThat(replay.path("channelRefundNo").asString()).isEqualTo(channelRefundNo);
        assertApiError(mvc.perform(signedPost("/channel/refunds",
                refundBody(merchantRefundNo, channelNo, 301L, "用户申请"))), 409,
                "IDEMPOTENCY_CONFLICT");
        assertApiError(mvc.perform(signedPost("/channel/refunds",
                refundBody(merchantRefundNo, channelNo, 300L, "其他原因"))), 409,
                "IDEMPOTENCY_CONFLICT");

        await("refund auto SUCCEEDED", () -> refundRow(merchantRefundNo) != null
                && "SUCCEEDED".equals(refundRow(merchantRefundNo).status()));
        JsonNode succeeded = getJson("/channel/refunds/" + channelRefundNo);
        assertThat(succeeded.path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(succeeded.path("completedAt").isNull()).isFalse();
        assertThat(succeeded.path("failReason").isNull()).isTrue();
        JsonNode byMerchant = getJson("/channel/refunds/by-merchant/" + merchantRefundNo);
        assertThat(byMerchant.path("channelRefundNo").asString()).isEqualTo(channelRefundNo);

        JsonNode same = body(mvc.perform(signedPost(
                        "/channel/refunds/" + channelRefundNo + "/complete",
                        completeBody("SUCCEEDED", null)))
                .andExpect(status().isOk()).andReturn());
        assertThat(same.path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(same.path("completedAt").asString())
                .isEqualTo(succeeded.path("completedAt").asString());
        assertApiError(mvc.perform(signedPost(
                        "/channel/refunds/" + channelRefundNo + "/complete",
                        completeBody("FAILED", "x"))), 409, "STATE_CONFLICT");
        assertApiError(mvc.perform(signedGet("/channel/refunds/MREF-missing")), 404, "NOT_FOUND");
        await("refund metrics exposed", () -> {
            String metrics = prometheus();
            return metrics.contains("mockpay_refund_total") && metrics.contains("event=\"succeeded\"");
        });
    }

    @Test
    void refundNextOutcomeFailedAutoCompletesAsFailedThenClears() throws Exception {
        postControl("{\"nextRefundOutcome\":\"FAILED\",\"refundCompletionDelayMillis\":100}");
        String channelNo = paidPayment(1000L);
        String firstRefundNo = unique("REF");
        JsonNode first = body(mvc.perform(signedPost("/channel/refunds",
                        refundBody(firstRefundNo, channelNo, 200L, "首次")))
                .andExpect(status().isCreated()).andReturn());
        String firstChannelNo = first.path("channelRefundNo").asString();
        await("first refund auto FAILED", () -> refundRow(firstRefundNo) != null
                && "FAILED".equals(refundRow(firstRefundNo).status()));
        JsonNode failed = getJson("/channel/refunds/" + firstChannelNo);
        assertThat(failed.path("status").asString()).isEqualTo("FAILED");
        assertThat(failed.path("failReason").asString()).isNotBlank();
        assertThat(failed.path("completedAt").isNull()).isFalse();
        assertThat(getControl().path("nextRefundOutcome").isNull()).isTrue();

        String secondRefundNo = unique("REF");
        mvc.perform(signedPost("/channel/refunds",
                        refundBody(secondRefundNo, channelNo, 200L, "第二次")))
                .andExpect(status().isCreated());
        await("second refund auto SUCCEEDED", () -> refundRow(secondRefundNo) != null
                && "SUCCEEDED".equals(refundRow(secondRefundNo).status()));
        JsonNode second = getJson("/channel/refunds/by-merchant/" + secondRefundNo);
        assertThat(second.path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(second.path("failReason").isNull()).isTrue();
        assertThat(getControl().path("nextRefundOutcome").isNull()).isTrue();
    }

    @Test
    void refundManualCompleteAndAmountGuards() throws Exception {
        postControl("{\"autoCompleteRefunds\":false}");
        String channelNo = paidPayment(1000L);
        String firstRefundNo = unique("REF");
        JsonNode first = body(mvc.perform(signedPost("/channel/refunds",
                        refundBody(firstRefundNo, channelNo, 300L, "用户申请")))
                .andExpect(status().isCreated()).andReturn());
        String firstChannelNo = first.path("channelRefundNo").asString();
        RefundRow pending = refundRow(firstRefundNo);
        assertThat(pending.status()).isEqualTo("PROCESSING");
        assertThat(pending.autoCompleteAt()).isNull();
        Thread.sleep(200);
        assertThat(refundRow(firstRefundNo).status()).isEqualTo("PROCESSING");
        assertThat(getJson("/channel/refunds/" + firstChannelNo).path("status").asString())
                .isEqualTo("PROCESSING");

        JsonNode done = body(mvc.perform(signedPost(
                        "/channel/refunds/" + firstChannelNo + "/complete",
                        completeBody("SUCCEEDED", null)))
                .andExpect(status().isOk()).andReturn());
        assertThat(done.path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(done.path("completedAt").isNull()).isFalse();
        assertThat(done.path("failReason").isNull()).isTrue();
        JsonNode again = body(mvc.perform(signedPost(
                        "/channel/refunds/" + firstChannelNo + "/complete",
                        completeBody("SUCCEEDED", null)))
                .andExpect(status().isOk()).andReturn());
        assertThat(again.path("completedAt").asString())
                .isEqualTo(done.path("completedAt").asString());
        assertApiError(mvc.perform(signedPost(
                        "/channel/refunds/" + firstChannelNo + "/complete",
                        completeBody("FAILED", "x"))), 409, "STATE_CONFLICT");

        String secondRefundNo = unique("REF");
        JsonNode second = body(mvc.perform(signedPost("/channel/refunds",
                        refundBody(secondRefundNo, channelNo, 400L, "用户申请")))
                .andExpect(status().isCreated()).andReturn());
        String secondChannelNo = second.path("channelRefundNo").asString();
        JsonNode failed = body(mvc.perform(signedPost(
                        "/channel/refunds/" + secondChannelNo + "/complete",
                        completeBody("FAILED", "渠道拒绝")))
                .andExpect(status().isOk()).andReturn());
        assertThat(failed.path("status").asString()).isEqualTo("FAILED");
        assertThat(failed.path("failReason").asString()).isEqualTo("渠道拒绝");
        assertThat(failed.path("completedAt").isNull()).isFalse();
        JsonNode failedAgain = body(mvc.perform(signedPost(
                        "/channel/refunds/" + secondChannelNo + "/complete",
                        completeBody("FAILED", "other")))
                .andExpect(status().isOk()).andReturn());
        assertThat(failedAgain.path("status").asString()).isEqualTo("FAILED");
        assertThat(failedAgain.path("failReason").asString()).isEqualTo("渠道拒绝");
        assertApiError(mvc.perform(signedPost(
                        "/channel/refunds/" + secondChannelNo + "/complete",
                        completeBody("SUCCEEDED", null))), 409, "STATE_CONFLICT");

        String thirdRefundNo = unique("REF");
        mvc.perform(signedPost("/channel/refunds",
                        refundBody(thirdRefundNo, channelNo, 700L, "剩余")))
                .andExpect(status().isCreated());
        assertApiError(mvc.perform(signedPost("/channel/refunds",
                refundBody(unique("REF"), channelNo, 1L, "超额"))), 409, "STATE_CONFLICT");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM mp_refund_orders WHERE channel_payment_no = ?",
                Long.class, channelNo)).isEqualTo(3L);

        String unpaidMerchantNo = unique("PAY");
        String unpaidChannelNo = createPayment(unpaidMerchantNo, 100L)
                .path("channelPaymentNo").asString();
        assertApiError(mvc.perform(signedPost("/channel/refunds",
                refundBody(unique("REF"), unpaidChannelNo, 50L, "x"))), 409, "STATE_CONFLICT");
        assertApiError(mvc.perform(signedPost("/channel/refunds",
                refundBody(unique("REF"), "MPAY-missing", 50L, "x"))), 404, "NOT_FOUND");
        assertApiError(mvc.perform(signedGet("/channel/refunds/by-merchant/REF-missing")), 404,
                "NOT_FOUND");
    }

    @Test
    void reconPaginationAndFilters() throws Exception {
        long payMax = maxId("mp_payment_orders");
        List<String> merchantNos = new ArrayList<>();
        List<Long> payIds = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String merchantNo = unique("PAY");
            merchantNos.add(merchantNo);
            createPayment(merchantNo, 100L + i);
            payIds.add(paymentRow(merchantNo).id());
        }
        JsonNode payPage1 = getJson("/channel/recon/payments?updatedAfterMillis=0&afterId="
                + payMax + "&limit=2");
        assertThat(payPage1.path("items").size()).isEqualTo(2);
        assertThat(payPage1.path("nextAfterId").asLong()).isEqualTo(payIds.get(1));
        assertItemFields(payPage1.path("items").get(0), "id", "channelPaymentNo",
                "merchantPaymentNo", "amountCents", "status", "externalTxnId", "paidAt",
                "failReason", "createdAt", "updatedAt");
        assertThat(payPage1.path("items").get(0).path("merchantPaymentNo").asString())
                .isEqualTo(merchantNos.get(0));
        assertThat(payPage1.path("items").get(1).path("merchantPaymentNo").asString())
                .isEqualTo(merchantNos.get(1));
        assertThat(payPage1.path("items").get(0).path("status").asString())
                .isEqualTo("INITIATED");
        assertThat(payPage1.path("items").get(0).path("externalTxnId").isNull()).isTrue();
        JsonNode payPage2 = getJson("/channel/recon/payments?updatedAfterMillis=0&afterId="
                + payPage1.path("nextAfterId").asLong() + "&limit=2");
        assertThat(payPage2.path("items").size()).isEqualTo(1);
        assertThat(payPage2.path("items").get(0).path("merchantPaymentNo").asString())
                .isEqualTo(merchantNos.get(2));
        assertThat(payPage2.path("nextAfterId").isNull()).isTrue();

        long nowMillis = System.currentTimeMillis();
        JsonNode recentPayments = getJson("/channel/recon/payments?updatedAfterMillis="
                + (nowMillis - 60_000) + "&afterId=" + payMax + "&limit=10");
        assertThat(recentPayments.path("items").size()).isEqualTo(3);
        JsonNode futurePayments = getJson("/channel/recon/payments?updatedAfterMillis="
                + (nowMillis + 60_000) + "&afterId=" + payMax + "&limit=10");
        assertThat(futurePayments.path("items").size()).isZero();
        assertThat(futurePayments.path("nextAfterId").isNull()).isTrue();
        mvc.perform(signedGet("/channel/recon/payments?afterId=" + payMax + "&limit=500"))
                .andExpect(status().isOk());
        mvc.perform(signedGet("/channel/recon/payments?afterId=" + payMax + "&limit=0"))
                .andExpect(status().isOk());
        assertApiError(mvc.perform(signedGet("/channel/recon/payments?afterId=-1")), 400,
                "BAD_REQUEST");
        assertApiError(mvc.perform(signedGet("/channel/recon/payments?updatedAfterMillis=-1")),
                400, "BAD_REQUEST");
        assertApiError(mvc.perform(signedGet("/channel/recon/payments?limit=abc")), 400,
                "BAD_REQUEST");

        long refundMax = maxId("mp_refund_orders");
        long callbackMax = maxId("mp_callback_deliveries");
        String channelNo = paidPayment(1000L);
        String refundA = unique("REF");
        String refundB = unique("REF");
        mvc.perform(signedPost("/channel/refunds", refundBody(refundA, channelNo, 200L, "A")))
                .andExpect(status().isCreated());
        mvc.perform(signedPost("/channel/refunds", refundBody(refundB, channelNo, 300L, "B")))
                .andExpect(status().isCreated());
        JsonNode refundPage1 = getJson("/channel/recon/refunds?afterId=" + refundMax + "&limit=1");
        assertThat(refundPage1.path("items").size()).isEqualTo(1);
        assertThat(refundPage1.path("items").get(0).path("merchantRefundNo").asString())
                .isEqualTo(refundA);
        assertItemFields(refundPage1.path("items").get(0), "id", "channelRefundNo",
                "merchantRefundNo", "channelPaymentNo", "amountCents", "status", "failReason",
                "completedAt", "createdAt", "updatedAt");
        assertThat(refundPage1.path("nextAfterId").isNull()).isFalse();
        JsonNode refundPage2 = getJson("/channel/recon/refunds?afterId="
                + refundPage1.path("nextAfterId").asLong() + "&limit=1");
        assertThat(refundPage2.path("items").size()).isEqualTo(1);
        assertThat(refundPage2.path("items").get(0).path("merchantRefundNo").asString())
                .isEqualTo(refundB);
        assertThat(refundPage2.path("nextAfterId").isNull()).isTrue();
        JsonNode futureRefunds = getJson("/channel/recon/refunds?updatedAfterMillis="
                + (System.currentTimeMillis() + 60_000) + "&afterId=" + refundMax + "&limit=10");
        assertThat(futureRefunds.path("items").size()).isZero();

        String cbPay1 = unique("PAY");
        String cbPay2 = unique("PAY");
        String cbChannel1 = createPayment(cbPay1, 111L).path("channelPaymentNo").asString();
        String cbChannel2 = createPayment(cbPay2, 222L).path("channelPaymentNo").asString();
        mvc.perform(signedPost("/channel/payments/" + cbChannel1 + "/confirm",
                confirmBody("SUCCESS", null))).andExpect(status().isOk());
        mvc.perform(signedPost("/channel/payments/" + cbChannel2 + "/confirm",
                confirmBody("SUCCESS", null))).andExpect(status().isOk());
        awaitCallbacks(cbPay1, 1);
        awaitCallbacks(cbPay2, 1);

        JsonNode allCallbacks = getJson("/channel/recon/callbacks?afterId=" + callbackMax
                + "&limit=10");
        assertThat(allCallbacks.path("items").size()).isEqualTo(3);
        JsonNode cbItem = null;
        for (JsonNode item : allCallbacks.path("items")) {
            if (cbPay1.equals(item.path("paymentNo").asString())) {
                cbItem = item;
            }
        }
        assertThat(cbItem).isNotNull();
        assertItemFields(cbItem, "id", "eventId", "eventType", "paymentNo", "externalTxnId",
                "payloadSha256", "status", "attemptCount", "deliveredAt", "createdAt");
        assertThat(cbItem.path("eventType").asString()).isEqualTo("PAYMENT_SUCCEEDED");
        assertThat(cbItem.path("status").asString()).isEqualTo("DELIVERED");
        assertThat(cbItem.path("attemptCount").asInt()).isEqualTo(1);
        assertThat(cbItem.path("externalTxnId").asString())
                .isEqualTo(paymentRow(cbPay1).externalTxnId());
        assertThat(cbItem.path("payloadSha256").asString()).isEqualTo(
                PaymentChannelProtocol.sha256Hex(receivedFor(cbPay1).get(0).bodyBytes()));
        assertThat(cbItem.path("deliveredAt").isNull()).isFalse();
        assertThat(cbItem.path("createdAt").isNull()).isFalse();

        JsonNode cbPage1 = getJson("/channel/recon/callbacks?afterId=" + callbackMax
                + "&limit=2");
        assertThat(cbPage1.path("items").size()).isEqualTo(2);
        long cbSecondId = cbPage1.path("items").get(1).path("id").asLong();
        assertThat(cbPage1.path("items").get(0).path("id").asLong())
                .isLessThan(cbSecondId);
        assertThat(cbPage1.path("nextAfterId").asLong()).isEqualTo(cbSecondId);
        JsonNode cbPage2 = getJson("/channel/recon/callbacks?afterId=" + cbSecondId
                + "&limit=2");
        assertThat(cbPage2.path("items").size()).isEqualTo(1);
        assertThat(cbPage2.path("nextAfterId").isNull()).isTrue();
        assertThat(cbPage2.path("items").get(0).path("id").asLong()).isGreaterThan(cbSecondId);
        JsonNode futureCallbacks = getJson("/channel/recon/callbacks?updatedAfterMillis="
                + (System.currentTimeMillis() + 60_000) + "&afterId=" + callbackMax
                + "&limit=10");
        assertThat(futureCallbacks.path("items").size()).isZero();
        JsonNode recentCallbacks = getJson("/channel/recon/callbacks?updatedAfterMillis="
                + (System.currentTimeMillis() - 60_000) + "&afterId=" + callbackMax
                + "&limit=10");
        assertThat(recentCallbacks.path("items").size()).isEqualTo(3);
    }

    @Test
    void hmacAndNonceRejections() throws Exception {
        String merchantNo = unique("PAY");
        String createBody = createPaymentBody(merchantNo, 100L, notifyUrl(), expireAtFuture());
        assertApiError(mvc.perform(post("/channel/payments")
                .contentType(MediaType.APPLICATION_JSON).content(createBody)), 401,
                "UNAUTHORIZED");
        assertApiError(mvc.perform(post("/channel/payments")
                        .contentType(MediaType.APPLICATION_JSON).content(createBody)
                        .header(PaymentChannelProtocol.TS_HEADER, timestamp())
                        .header(PaymentChannelProtocol.NONCE_HEADER, nonce())
                        .header(PaymentChannelProtocol.SIG_HEADER, "0".repeat(64))),
                401, "UNAUTHORIZED");
        assertApiError(mvc.perform(signedRequest("POST", "/channel/payments", createBody,
                        Long.toString(Instant.now().getEpochSecond() - 1000), nonce())),
                401, "UNAUTHORIZED");
        assertApiError(mvc.perform(signedRequest("POST", "/channel/payments", createBody,
                timestamp(), "short")), 401, "UNAUTHORIZED");

        String signedBody = createPaymentBody(unique("PAY"), 100L, notifyUrl(), expireAtFuture());
        String tamperedBody = createPaymentBody(unique("PAY"), 200L, notifyUrl(), expireAtFuture());
        String tamperTs = timestamp();
        String tamperNonce = nonce();
        assertApiError(mvc.perform(post("/channel/payments")
                        .contentType(MediaType.APPLICATION_JSON).content(tamperedBody)
                        .header(PaymentChannelProtocol.TS_HEADER, tamperTs)
                        .header(PaymentChannelProtocol.NONCE_HEADER, tamperNonce)
                        .header(PaymentChannelProtocol.SIG_HEADER, HmacSigner.sign(API_SECRET,
                                "POST", "/channel/payments", tamperTs, tamperNonce,
                                signedBody.getBytes(StandardCharsets.UTF_8)))),
                401, "UNAUTHORIZED");

        String replayTarget = "/channel/recon/payments?afterId=0&limit=1";
        String replayTs = timestamp();
        String replayNonce = nonce();
        mvc.perform(signedRequest("GET", replayTarget, null, replayTs, replayNonce))
                .andExpect(status().isOk());
        assertApiError(mvc.perform(signedRequest("GET", replayTarget, null, replayTs, replayNonce)),
                401, "UNAUTHORIZED");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM mp_request_nonces WHERE nonce = ?", Long.class, replayNonce))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject(
                "SELECT expires_at > created_at FROM mp_request_nonces WHERE nonce = ?",
                Boolean.class, replayNonce)).isTrue();
        assertApiError(mvc.perform(signedRequest("GET", replayTarget, null, timestamp(),
                replayNonce)), 401, "UNAUTHORIZED");

        String freshNonce = nonce();
        assertApiError(mvc.perform(get(replayTarget)
                        .header(PaymentChannelProtocol.TS_HEADER, timestamp())
                        .header(PaymentChannelProtocol.NONCE_HEADER, freshNonce)
                        .header(PaymentChannelProtocol.SIG_HEADER, "f".repeat(64))),
                401, "UNAUTHORIZED");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM mp_request_nonces WHERE nonce = ?", Long.class, freshNonce))
                .isZero();

        String signedTarget = "/channel/recon/payments?afterId=0&limit=2";
        String sentTarget = "/channel/recon/payments?afterId=0&limit=1";
        String queryTs = timestamp();
        String queryNonce = nonce();
        assertApiError(mvc.perform(get(sentTarget)
                        .header(PaymentChannelProtocol.TS_HEADER, queryTs)
                        .header(PaymentChannelProtocol.NONCE_HEADER, queryNonce)
                        .header(PaymentChannelProtocol.SIG_HEADER, HmacSigner.sign(API_SECRET,
                                "GET", signedTarget, queryTs, queryNonce, new byte[0]))),
                401, "UNAUTHORIZED");

        assertApiError(mvc.perform(get("/channel/unknown")), 401, "UNAUTHORIZED");
        assertApiError(mvc.perform(signedGet("/channel/unknown")), 404, "NOT_FOUND");
        assertApiError(mvc.perform(get("/unknown")), 404, "NOT_FOUND");
        assertApiError(mvc.perform(signedGet("/channel/payments/MPAY-missing")), 404,
                "NOT_FOUND");
        assertApiError(mvc.perform(signedPost("/channel/payments/MPAY-missing/confirm",
                confirmBody("SUCCESS", null))), 404, "NOT_FOUND");
        assertApiError(mvc.perform(signedPost("/channel/payments", "{")), 400, "BAD_REQUEST");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM mp_payment_orders WHERE merchant_payment_no = ?",
                Long.class, merchantNo)).isZero();
    }

    @Test
    void testControlRequiresHmacAndValidatesUpdates() throws Exception {
        assertApiError(mvc.perform(get("/channel/test/control")), 401, "UNAUTHORIZED");
        assertApiError(mvc.perform(post("/channel/test/control")
                .contentType(MediaType.APPLICATION_JSON).content("{}")), 401, "UNAUTHORIZED");
        JsonNode control = getControl();
        assertThat(control.path("callbackDelayMillis").asInt()).isZero();
        assertThat(control.path("duplicateCallbacks").asInt()).isZero();
        assertThat(control.path("failCallbackAttempts").asInt()).isZero();
        assertThat(control.path("autoCompleteRefunds").asBoolean()).isTrue();
        assertThat(control.path("refundCompletionDelayMillis").asInt()).isEqualTo(150);
        assertThat(control.path("nextRefundOutcome").isNull()).isTrue();
        assertThat(control.path("deliveryEnabled").asBoolean()).isTrue();

        JsonNode partial = body(mvc.perform(signedPost("/channel/test/control",
                        "{\"callbackDelayMillis\":500}"))
                .andExpect(status().isOk()).andReturn());
        assertThat(partial.path("callbackDelayMillis").asInt()).isEqualTo(500);
        assertThat(partial.path("autoCompleteRefunds").asBoolean()).isTrue();
        assertThat(partial.path("refundCompletionDelayMillis").asInt()).isEqualTo(150);

        JsonNode outcome = body(mvc.perform(signedPost("/channel/test/control",
                        "{\"nextRefundOutcome\":\"FAILED\",\"autoCompleteRefunds\":false}"))
                .andExpect(status().isOk()).andReturn());
        assertThat(outcome.path("nextRefundOutcome").asString()).isEqualTo("FAILED");
        assertThat(outcome.path("autoCompleteRefunds").asBoolean()).isFalse();
        JsonNode cleared = body(mvc.perform(signedPost("/channel/test/control",
                        "{\"nextRefundOutcome\":null}"))
                .andExpect(status().isOk()).andReturn());
        assertThat(cleared.path("nextRefundOutcome").isNull()).isTrue();

        assertApiError(mvc.perform(signedPost("/channel/test/control",
                "{\"callbackDelayMillis\":-1}")), 400, "VALIDATION_FAILED");
        assertApiError(mvc.perform(signedPost("/channel/test/control",
                "{\"deliveryEnabled\":\"yes\"}")), 400, "VALIDATION_FAILED");
        assertApiError(mvc.perform(signedPost("/channel/test/control",
                "{\"nextRefundOutcome\":\"SUCCESS\"}")), 400, "VALIDATION_FAILED");
        assertApiError(mvc.perform(signedPost("/channel/test/control",
                "{\"duplicateCallbacks\":1.5}")), 400, "VALIDATION_FAILED");
        assertApiError(mvc.perform(signedPost("/channel/test/control", "{")), 400, "BAD_REQUEST");
    }

    @Test
    void cashierPageIsReadOnly() throws Exception {
        String merchantNo = unique("PAY");
        String channelNo = createPayment(merchantNo, 321L).path("channelPaymentNo").asString();
        MvcResult page = mvc.perform(get("/mockpay/cashier/" + channelNo))
                .andExpect(status().isOk()).andReturn();
        assertThat(page.getResponse().getContentType()).contains("text/html");
        String html = page.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(html).contains(channelNo).contains(merchantNo).contains("INITIATED");
        MvcResult missing = mvc.perform(get("/mockpay/cashier/MPAY-missing"))
                .andExpect(status().isNotFound()).andReturn();
        assertThat(missing.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("支付单不存在");
    }

    @Test
    void concurrentConfirmSuccessProducesSingleCallbackAndTxn() throws Exception {
        String merchantNo = unique("PAY");
        String channelNo = createPayment(merchantNo, 880L).path("channelPaymentNo").asString();
        String target = "/channel/payments/" + channelNo + "/confirm";
        String confirmJson = confirmBody("SUCCESS", null);
        List<MvcResult> results = runConcurrently(2,
                index -> mvc.perform(signedPost(target, confirmJson)).andReturn());
        assertThat(results).extracting(result -> result.getResponse().getStatus())
                .containsOnly(200);
        Set<String> txns = new HashSet<>();
        for (MvcResult result : results) {
            txns.add(body(result).path("externalTxnId").asString());
        }
        assertThat(txns).hasSize(1);
        assertThat(txns.iterator().next()).startsWith("MPTXN-");
        awaitCallbacks(merchantNo, 1);
        assertThat(deliveryCount(merchantNo)).isEqualTo(1);
        assertThat(receivedFor(merchantNo)).hasSize(1);
        assertThat(paymentRow(merchantNo).status()).isEqualTo("PAID");
    }

    @Test
    void concurrentRefundsCannotExceedPaymentAmount() throws Exception {
        postControl("{\"autoCompleteRefunds\":false}");
        String channelNo = paidPayment(1000L);
        List<String> refundNos = List.of(unique("REF"), unique("REF"));
        List<MvcResult> results = runConcurrently(2, index -> mvc.perform(
                signedPost("/channel/refunds",
                        refundBody(refundNos.get(index), channelNo, 600L, "并发退款")))
                .andReturn());
        assertThat(results).extracting(result -> result.getResponse().getStatus())
                .containsExactlyInAnyOrder(201, 409);
        MvcResult createdResult = results.stream()
                .filter(result -> result.getResponse().getStatus() == 201)
                .findFirst().orElseThrow();
        MvcResult conflictResult = results.stream()
                .filter(result -> result.getResponse().getStatus() == 409)
                .findFirst().orElseThrow();
        JsonNode created = body(createdResult);
        JsonNode conflict = body(conflictResult);
        assertThat(created.path("status").asString()).isEqualTo("PROCESSING");
        assertThat(conflict.path("code").asString()).isEqualTo("STATE_CONFLICT");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM mp_refund_orders WHERE channel_payment_no = ?",
                Long.class, channelNo)).isEqualTo(1L);
    }

    private JsonNode createPayment(String merchantNo, long amountCents) throws Exception {
        return createPayment(merchantNo, amountCents, expireAtFuture());
    }

    private JsonNode createPayment(String merchantNo, long amountCents, String expireAt)
            throws Exception {
        return body(mvc.perform(signedPost("/channel/payments",
                        createPaymentBody(merchantNo, amountCents, notifyUrl(), expireAt)))
                .andExpect(status().isCreated()).andReturn());
    }

    private String paidPayment(long amountCents) throws Exception {
        String merchantNo = unique("PAY");
        String channelNo = createPayment(merchantNo, amountCents).path("channelPaymentNo").asString();
        mvc.perform(signedPost("/channel/payments/" + channelNo + "/confirm",
                confirmBody("SUCCESS", null))).andExpect(status().isOk());
        awaitCallbacks(merchantNo, 1);
        return channelNo;
    }

    private JsonNode getJson(String target) throws Exception {
        return body(mvc.perform(signedGet(target)).andExpect(status().isOk()).andReturn());
    }

    private JsonNode getControl() throws Exception {
        return getJson("/channel/test/control");
    }

    private void postControl(String json) throws Exception {
        mvc.perform(signedPost("/channel/test/control", json)).andExpect(status().isOk());
    }

    private String prometheus() {
        try {
            return mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        } catch (Exception error) {
            throw new IllegalStateException("prometheus scrape failed", error);
        }
    }

    private MockHttpServletRequestBuilder signedGet(String target) {
        String timestamp = timestamp();
        String nonce = nonce();
        return get(target)
                .header(PaymentChannelProtocol.TS_HEADER, timestamp)
                .header(PaymentChannelProtocol.NONCE_HEADER, nonce)
                .header(PaymentChannelProtocol.SIG_HEADER, HmacSigner.sign(API_SECRET, "GET",
                        target, timestamp, nonce, new byte[0]));
    }

    private MockHttpServletRequestBuilder signedPost(String target, String json) {
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        String timestamp = timestamp();
        String nonce = nonce();
        return post(target)
                .contentType(MediaType.APPLICATION_JSON)
                .content(payload)
                .header(PaymentChannelProtocol.TS_HEADER, timestamp)
                .header(PaymentChannelProtocol.NONCE_HEADER, nonce)
                .header(PaymentChannelProtocol.SIG_HEADER, HmacSigner.sign(API_SECRET, "POST",
                        target, timestamp, nonce, payload));
    }

    private MockHttpServletRequestBuilder signedRequest(String method, String target, String json,
                                                       String timestamp, String nonce) {
        byte[] payload = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
        String signature = HmacSigner.sign(API_SECRET, method, target, timestamp, nonce, payload);
        MockHttpServletRequestBuilder builder = "GET".equals(method) ? get(target) : post(target);
        if (json != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(payload);
        }
        return builder.header(PaymentChannelProtocol.TS_HEADER, timestamp)
                .header(PaymentChannelProtocol.NONCE_HEADER, nonce)
                .header(PaymentChannelProtocol.SIG_HEADER, signature);
    }

    private List<MvcResult> runConcurrently(int count, IndexedRequest action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return action.perform(index);
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<MvcResult> results = new ArrayList<>();
            for (Future<MvcResult> future : futures) {
                results.add(future.get(20, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static JsonNode assertValidCallback(ReceivedCallback callback) {
        String timestamp = callback.header(PaymentChannelProtocol.TS_HEADER);
        String nonce = callback.header(PaymentChannelProtocol.NONCE_HEADER);
        String signature = callback.header(PaymentChannelProtocol.SIG_HEADER);
        assertThat(timestamp).isNotBlank();
        assertThat(nonce).matches("[0-9a-f]{32}");
        assertThat(signature).isNotBlank();
        assertThat(Math.abs(Instant.now().getEpochSecond() - Long.parseLong(timestamp)))
                .isLessThanOrEqualTo(60L);
        assertThat(HmacSigner.verify(CALLBACK_SECRET, "POST", CALLBACK_PATH, timestamp, nonce,
                callback.bodyBytes(), signature)).isTrue();
        JsonNode node = JSON.readTree(callback.body());
        assertThat(node.path("eventId").asString()).startsWith("MPEVT-");
        assertThat(node.path("occurredAt").asString())
                .matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
        return node;
    }

    private List<ReceivedCallback> receivedFor(String paymentNo) {
        List<ReceivedCallback> matches = new ArrayList<>();
        for (ReceivedCallback callback : RECEIVED) {
            if (paymentNo.equals(JSON.readTree(callback.body()).path("paymentNo").asString())) {
                matches.add(callback);
            }
        }
        return matches;
    }

    private List<ReceivedCallback> awaitCallbacks(String paymentNo, int count) {
        await("at least " + count + " callbacks for " + paymentNo,
                () -> receivedFor(paymentNo).size() >= count);
        return receivedFor(paymentNo);
    }

    private static String eventNonce(ReceivedCallback callback) {
        return callback.header(PaymentChannelProtocol.NONCE_HEADER);
    }

    private static String eventId(ReceivedCallback callback) {
        return JSON.readTree(callback.body()).path("eventId").asString();
    }

    private List<DeliveryRow> deliveries(String merchantNo) {
        return jdbc.query("""
                SELECT id, event_id, event_type, status, attempt_count, last_error, delivered_at,
                       lease_owner, locked_until, next_attempt_at, created_at, signature,
                       payload_sha256
                  FROM mp_callback_deliveries
                 WHERE merchant_payment_no = ?
                 ORDER BY id
                """, (rs, rowNum) -> new DeliveryRow(
                rs.getLong("id"),
                rs.getString("event_id"),
                rs.getString("event_type"),
                rs.getString("status"),
                rs.getInt("attempt_count"),
                rs.getString("last_error"),
                rs.getObject("delivered_at", LocalDateTime.class),
                rs.getString("lease_owner"),
                rs.getObject("locked_until", LocalDateTime.class),
                rs.getObject("next_attempt_at", LocalDateTime.class),
                rs.getObject("created_at", LocalDateTime.class),
                rs.getString("signature"),
                rs.getString("payload_sha256")), merchantNo);
    }

    private long deliveryCount(String merchantNo) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM mp_callback_deliveries WHERE merchant_payment_no = ?",
                Long.class, merchantNo);
        return count == null ? 0L : count;
    }

    private PaymentRow paymentRow(String merchantNo) {
        List<PaymentRow> rows = jdbc.query("""
                SELECT id, channel_payment_no, status, external_txn_id, paid_at, fail_reason, version
                  FROM mp_payment_orders
                 WHERE merchant_payment_no = ?
                """, (rs, rowNum) -> new PaymentRow(
                rs.getLong("id"),
                rs.getString("channel_payment_no"),
                rs.getString("status"),
                rs.getString("external_txn_id"),
                rs.getObject("paid_at", LocalDateTime.class),
                rs.getString("fail_reason"),
                rs.getInt("version")), merchantNo);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private RefundRow refundRow(String merchantRefundNo) {
        List<RefundRow> rows = jdbc.query("""
                SELECT id, channel_refund_no, merchant_refund_no, status, fail_reason,
                       auto_complete_at, completed_at
                  FROM mp_refund_orders
                 WHERE merchant_refund_no = ?
                """, (rs, rowNum) -> new RefundRow(
                rs.getLong("id"),
                rs.getString("channel_refund_no"),
                rs.getString("merchant_refund_no"),
                rs.getString("status"),
                rs.getString("fail_reason"),
                rs.getObject("auto_complete_at", LocalDateTime.class),
                rs.getObject("completed_at", LocalDateTime.class)), merchantRefundNo);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private long maxId(String table) {
        Long value = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM " + table, Long.class);
        return value == null ? 0L : value;
    }

    private static String createPaymentBody(String merchantPaymentNo, long amountCents,
                                            String notifyUrl, String expireAt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("merchantPaymentNo", merchantPaymentNo);
        body.put("amountCents", amountCents);
        body.put("subject", "order:1");
        body.put("expireAt", expireAt);
        body.put("notifyUrl", notifyUrl);
        return JSON.writeValueAsString(body);
    }

    private static String confirmBody(String result, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("result", result);
        body.put("reason", reason);
        return JSON.writeValueAsString(body);
    }

    private static String completeBody(String result, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("result", result);
        body.put("reason", reason);
        return JSON.writeValueAsString(body);
    }

    private static String refundBody(String merchantRefundNo, String channelPaymentNo,
                                     long amountCents, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("merchantRefundNo", merchantRefundNo);
        body.put("channelPaymentNo", channelPaymentNo);
        body.put("amountCents", amountCents);
        body.put("reason", reason);
        return JSON.writeValueAsString(body);
    }

    private static String notifyUrl() {
        return "http://127.0.0.1:" + callbackPort + CALLBACK_PATH;
    }

    private static String expireAtFuture() {
        return LocalDateTime.now(Clock.systemUTC()).plusMinutes(15)
                .truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    private static String timestamp() {
        return Long.toString(Instant.now().getEpochSecond());
    }

    private static String nonce() {
        return "it-" + UUID.randomUUID().toString().replace("-", "");
    }

    private static JsonNode body(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static void assertItemFields(JsonNode item, String... fields) {
        for (String field : fields) {
            assertThat(item.has(field)).as("field " + field).isTrue();
        }
    }

    private static void assertApiError(ResultActions actions, int expectedStatus,
                                       String expectedCode) throws Exception {
        MvcResult result = actions.andExpect(status().is(expectedStatus)).andReturn();
        JsonNode node = body(result);
        assertThat(node.path("code").asString()).isEqualTo(expectedCode);
        assertThat(node.path("message").asString()).isNotBlank();
    }

    @FunctionalInterface
    private interface IndexedRequest {
        MvcResult perform(int index) throws Exception;
    }

    private static final class ReceivedCallback {

        private final Map<String, String> headers;
        private final String body;
        private final int responseStatus;
        private final Instant receivedAt;

        private ReceivedCallback(Map<String, String> headers, String body, int responseStatus,
                                 Instant receivedAt) {
            this.headers = headers;
            this.body = body;
            this.responseStatus = responseStatus;
            this.receivedAt = receivedAt;
        }

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        String body() {
            return body;
        }

        byte[] bodyBytes() {
            return body.getBytes(StandardCharsets.UTF_8);
        }

        int responseStatus() {
            return responseStatus;
        }

        Instant receivedAt() {
            return receivedAt;
        }
    }

    private record DeliveryRow(long id, String eventId, String eventType, String status,
                               int attemptCount, String lastError, LocalDateTime deliveredAt,
                               String leaseOwner, LocalDateTime lockedUntil,
                               LocalDateTime nextAttemptAt, LocalDateTime createdAt,
                               String signature, String payloadSha256) {
    }

    private record PaymentRow(long id, String channelPaymentNo, String status,
                              String externalTxnId, LocalDateTime paidAt, String failReason,
                              int version) {
    }

    private record RefundRow(long id, String channelRefundNo, String merchantRefundNo,
                             String status, String failReason, LocalDateTime autoCompleteAt,
                             LocalDateTime completedAt) {
    }
}
