package com.bookfriend.foundation.mockpay;

import static com.bookfriend.foundation.mockpay.support.MockPayItSupport.await;
import static com.bookfriend.foundation.mockpay.support.MockPayItSupport.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.mockpay.support.MockPayItSupport;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@EnabledIf("com.bookfriend.foundation.mockpay.support.MockPayItSupport#dockerOrExternalAvailable")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MockPayTestModeDisabledIT {

    private static final String API_SECRET = "it-disabled-channel-secret-0123456789abcdef";
    private static final String CALLBACK_SECRET = "it-disabled-callback-secret-0123456789abcdef";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        MockPayItSupport.register(registry);
        registry.add("bookfriend.channel.api-secret", () -> API_SECRET);
        registry.add("bookfriend.channel.callback-secret", () -> CALLBACK_SECRET);
        registry.add("bookfriend.channel.test-mode", () -> "false");
        registry.add("bookfriend.channel.callback.poll-ms", () -> "60000");
        registry.add("bookfriend.channel.callback.max-attempts", () -> "1");
        registry.add("bookfriend.channel.callback.retry-base-ms", () -> "100");
        registry.add("bookfriend.channel.callback.retry-max-ms", () -> "200");
        registry.add("bookfriend.channel.callback.lease-seconds", () -> "30");
        registry.add("bookfriend.channel.callback.connect-timeout-ms", () -> "300");
        registry.add("bookfriend.channel.callback.read-timeout-ms", () -> "300");
        registry.add("bookfriend.channel.refund.auto-complete", () -> "true");
        registry.add("bookfriend.channel.refund.completion-delay-ms", () -> "50");
        registry.add("bookfriend.channel.refund.completion-poll-ms", () -> "25");
        registry.add("bookfriend.channel.payment.expire-poll-ms", () -> "50");
        registry.add("bookfriend.channel.metrics-poll-ms", () -> "100");
        registry.add("bookfriend.channel.nonce.cleanup-poll-ms", () -> "60000");
        registry.add("bookfriend.scheduling.pool-size", () -> "4");
        registry.add("bookfriend.scheduling.await-termination-seconds", () -> "1");
        registry.add("spring.lifecycle.timeout-per-shutdown-phase", () -> "1s");
    }

    @Autowired
    private MockMvc mvc;

    @Test
    void testControlEndpointsAreNotRegisteredWhenTestModeDisabled() throws Exception {
        assertApiError(mvc.perform(get("/channel/test/control")), 404, "NOT_FOUND");
        assertApiError(mvc.perform(post("/channel/test/control")
                .contentType(MediaType.APPLICATION_JSON).content("{}")), 404, "NOT_FOUND");
        assertApiError(mvc.perform(signedGet("/channel/test/control")), 404, "NOT_FOUND");
        assertApiError(mvc.perform(signedPost("/channel/test/control", "{}")), 404, "NOT_FOUND");

        assertApiError(mvc.perform(get("/channel/unknown")), 401, "UNAUTHORIZED");
        assertApiError(mvc.perform(signedGet("/channel/unknown")), 404, "NOT_FOUND");
        assertApiError(mvc.perform(get("/unknown")), 404, "NOT_FOUND");
        assertApiError(mvc.perform(signedGet("/channel/payments/MPAY-missing")), 404,
                "NOT_FOUND");
        assertApiError(mvc.perform(post("/channel/payments")
                .contentType(MediaType.APPLICATION_JSON).content("{}")), 401, "UNAUTHORIZED");
    }

    @Test
    void signedPaymentAndRefundLifecycleWorksWithoutTestControl() throws Exception {
        String merchantNo = unique("PAY");
        String expireAt = LocalDateTime.now(Clock.systemUTC()).plusMinutes(15)
                .truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        String createBody = "{\"merchantPaymentNo\":\"" + merchantNo + "\",\"amountCents\":800,"
                + "\"subject\":\"order:1\",\"expireAt\":\"" + expireAt + "\","
                + "\"notifyUrl\":\"http://127.0.0.1:9/api/payments/mock/callback\"}";
        MvcResult createdResult = mvc.perform(signedPost("/channel/payments", createBody))
                .andExpect(status().isCreated()).andReturn();
        JsonNode created = body(createdResult);
        String channelNo = created.path("channelPaymentNo").asString();
        assertThat(channelNo).startsWith("MPAY-");
        assertThat(created.path("status").asString()).isEqualTo("INITIATED");
        assertThat(created.path("payUrl").asString())
                .isEqualTo("http://mock-payment:8091/mockpay/cashier/" + channelNo);

        JsonNode fetched = body(mvc.perform(signedGet("/channel/payments/" + channelNo))
                .andExpect(status().isOk()).andReturn());
        assertThat(fetched.path("merchantPaymentNo").asString()).isEqualTo(merchantNo);

        JsonNode paid = body(mvc.perform(signedPost(
                        "/channel/payments/" + channelNo + "/confirm", confirmBody("SUCCESS", null)))
                .andExpect(status().isOk()).andReturn());
        assertThat(paid.path("status").asString()).isEqualTo("PAID");
        assertThat(paid.path("externalTxnId").asString()).startsWith("MPTXN-");
        assertApiError(mvc.perform(signedPost(
                        "/channel/payments/" + channelNo + "/confirm", confirmBody("FAILED", "x"))),
                409, "STATE_CONFLICT");

        String merchantRefundNo = unique("REF");
        JsonNode refund = body(mvc.perform(signedPost("/channel/refunds",
                        refundBody(merchantRefundNo, channelNo, 200L, "用户申请")))
                .andExpect(status().isCreated()).andReturn());
        assertThat(refund.path("status").asString()).isEqualTo("PROCESSING");
        assertThat(refund.path("channelRefundNo").asString()).startsWith("MREF-");
        await("refund auto completed without test control",
                () -> "SUCCEEDED".equals(refundStatus(merchantRefundNo)));
        JsonNode completed = body(mvc.perform(
                        signedGet("/channel/refunds/by-merchant/" + merchantRefundNo))
                .andExpect(status().isOk()).andReturn());
        assertThat(completed.path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(completed.path("completedAt").isNull()).isFalse();
        assertThat(completed.path("failReason").isNull()).isTrue();

        JsonNode recon = body(mvc.perform(
                        signedGet("/channel/recon/payments?afterId=0&limit=200"))
                .andExpect(status().isOk()).andReturn());
        boolean found = false;
        for (JsonNode item : recon.path("items")) {
            if (merchantNo.equals(item.path("merchantPaymentNo").asString())) {
                found = true;
                assertThat(item.path("status").asString()).isEqualTo("PAID");
                assertThat(item.path("externalTxnId").asString())
                        .isEqualTo(paid.path("externalTxnId").asString());
            }
        }
        assertThat(found).isTrue();

        JsonNode callbacks = body(mvc.perform(
                        signedGet("/channel/recon/callbacks?afterId=0&limit=200"))
                .andExpect(status().isOk()).andReturn());
        boolean callbackFound = false;
        for (JsonNode item : callbacks.path("items")) {
            if (merchantNo.equals(item.path("paymentNo").asString())) {
                callbackFound = true;
                assertThat(item.path("eventType").asString()).isEqualTo("PAYMENT_SUCCEEDED");
                assertThat(item.path("externalTxnId").asString())
                        .isEqualTo(paid.path("externalTxnId").asString());
            }
        }
        assertThat(callbackFound).isTrue();
    }

    @Test
    void actuatorHealthAndPrometheusArePublic() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
        MvcResult prometheus = mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk()).andReturn();
        String metrics = prometheus.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(metrics).contains("mockpay_callback_delivery_pending");
        assertThat(metrics).contains("mockpay_callback_delivery_dead");
    }

    private String refundStatus(String merchantRefundNo) {
        try {
            String response = mvc.perform(
                            signedGet("/channel/refunds/by-merchant/" + merchantRefundNo))
                    .andExpect(status().isOk()).andReturn().getResponse()
                    .getContentAsString(StandardCharsets.UTF_8);
            return body(response).path("status").asString();
        } catch (Exception error) {
            return null;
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

    private static String timestamp() {
        return Long.toString(Instant.now().getEpochSecond());
    }

    private static String nonce() {
        return "it-" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String confirmBody(String result, String reason) {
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

    private static JsonNode body(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static JsonNode body(String json) {
        return JSON.readTree(json);
    }

    private static void assertApiError(org.springframework.test.web.servlet.ResultActions actions,
                                       int expectedStatus, String expectedCode) throws Exception {
        MvcResult result = actions.andExpect(status().is(expectedStatus)).andReturn();
        JsonNode node = body(result);
        assertThat(node.path("code").asString()).isEqualTo(expectedCode);
        assertThat(node.path("message").asString()).isNotBlank();
    }
}
