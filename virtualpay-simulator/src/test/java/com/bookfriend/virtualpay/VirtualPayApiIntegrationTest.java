package com.bookfriend.virtualpay;

import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.virtualpay.config.VirtualPayProperties;
import com.bookfriend.virtualpay.crypto.PemSupport;
import com.bookfriend.virtualpay.crypto.Rsa2Signer;
import com.bookfriend.virtualpay.repo.NotifyTaskRepository;
import com.bookfriend.virtualpay.service.NotifyDispatcher;
import com.bookfriend.virtualpay.support.NotifyReceiver;
import com.bookfriend.virtualpay.support.VpTestClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Black-box tests for the VirtualPay protocol: RSA2 auth, trades, cashier, callbacks, refunds, bills. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class VirtualPayApiIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern NONCE_PATTERN = Pattern.compile("name=\"nonce\" value=\"([^\"]+)\"");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    VirtualPayProperties properties;

    @Autowired
    NotifyDispatcher notifyDispatcher;

    @Autowired
    NotifyTaskRepository notifyTaskRepository;

    @org.springframework.beans.factory.annotation.Value("${bf.virtualpay.test-only.merchant-private-key}")
    String merchantPrivateKeyBase64;

    private VpTestClient client;
    private PrivateKey platformPrivateKeyPublic;
    private PublicKey platformPublicKey;
    private NotifyReceiver receiver;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM vp_notify_tasks");
        jdbc.update("DELETE FROM vp_refund_trades");
        jdbc.update("DELETE FROM vp_trades");
        jdbc.update("DELETE FROM vp_nonces");
        jdbc.update("DELETE FROM vp_bills");
        PrivateKey merchantPrivate = Rsa2Signer.parsePrivateKey(PemSupport.toPrivatePem(merchantPrivateKeyBase64));
        client = new VpTestClient(
                port, properties.getAuth().getAppId(), properties.getAuth().getMerchantKid(), merchantPrivate);
        platformPublicKey = Rsa2Signer.parsePublicKey(
                PemSupport.toPublicPem(properties.getAuth().getPlatformPublicKey()));
        receiver = new NotifyReceiver();
    }

    @AfterEach
    void tearDown() {
        receiver.close();
    }

    @Test
    void createTradeIsIdempotentPerOutTradeNoAndRejectsAmountMismatch() throws Exception {
        String outTradeNo = "ord_" + unique();
        Map<String, Object> business = tradeRequest(outTradeNo, 100L, receiver.notifyUrl());

        HttpResponse<String> first = client.post("/vp/v1/trades", business);
        assertThat(first.statusCode()).isEqualTo(200);
        JsonNode firstData = VpTestClient.json(first).get("data");
        String tradeNo = firstData.get("tradeNo").asText();
        assertThat(tradeNo).startsWith("vpt_");
        assertThat(firstData.get("status").asText()).isEqualTo("CREATED");
        assertThat(firstData.get("payUrl").asText()).endsWith("/vp/cashier/" + tradeNo);

        HttpResponse<String> replay = client.post("/vp/v1/trades", business);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(VpTestClient.json(replay).get("data").get("tradeNo").asText())
                .isEqualTo(tradeNo);

        Map<String, Object> differentAmount = tradeRequest(outTradeNo, 200L, receiver.notifyUrl());
        HttpResponse<String> mismatch = client.post("/vp/v1/trades", differentAmount);
        assertThat(mismatch.statusCode()).isEqualTo(409);
        assertThat(VpTestClient.json(mismatch).get("code").asText()).isEqualTo("TRADE_EXISTS_AMOUNT_MISMATCH");

        Map<String, Object> foreignNotify = tradeRequest("ord_" + unique(), 100L, "http://evil.example/cb");
        HttpResponse<String> rejected = client.post("/vp/v1/trades", foreignNotify);
        assertThat(rejected.statusCode()).isEqualTo(400);
        assertThat(VpTestClient.json(rejected).get("code").asText()).isEqualTo("NOTIFY_URL_NOT_ALLOWED");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vp_trades", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void signedRequestsRejectTamperedSignatureExpiredTimestampReplayAndUnknownKeys() throws Exception {
        Map<String, Object> business = tradeRequest("ord_" + unique(), 100L, receiver.notifyUrl());

        Map<String, Object> tampered = client.signedParams(
                business,
                properties.getAuth().getAppId(),
                properties.getAuth().getMerchantKid(),
                System.currentTimeMillis(),
                VpTestClient.randomNonce());
        tampered.put("amountFen", 1L);
        HttpResponse<String> badSignature = client.postSigned("/vp/v1/trades", tampered);
        assertThat(badSignature.statusCode()).isEqualTo(401);
        assertThat(VpTestClient.json(badSignature).get("code").asText()).isEqualTo("SIGNATURE_INVALID");

        Map<String, Object> unknownKid = client.signedParams(
                business,
                properties.getAuth().getAppId(),
                "kid_unknown",
                System.currentTimeMillis(),
                VpTestClient.randomNonce());
        HttpResponse<String> kidResponse = client.postSigned("/vp/v1/trades", unknownKid);
        assertThat(kidResponse.statusCode()).isEqualTo(401);
        assertThat(VpTestClient.json(kidResponse).get("code").asText()).isEqualTo("KID_NOT_FOUND");

        Map<String, Object> expired = client.signedParams(
                business,
                properties.getAuth().getAppId(),
                properties.getAuth().getMerchantKid(),
                System.currentTimeMillis() - 600_000L,
                VpTestClient.randomNonce());
        HttpResponse<String> expiredResponse = client.postSigned("/vp/v1/trades", expired);
        assertThat(expiredResponse.statusCode()).isEqualTo(401);
        assertThat(VpTestClient.json(expiredResponse).get("code").asText()).isEqualTo("SIGNATURE_EXPIRED");

        String nonce = VpTestClient.randomNonce();
        Map<String, Object> replayable = client.signedParams(
                business,
                properties.getAuth().getAppId(),
                properties.getAuth().getMerchantKid(),
                System.currentTimeMillis(),
                nonce);
        assertThat(client.postSigned("/vp/v1/trades", replayable).statusCode()).isEqualTo(200);
        HttpResponse<String> replayed = client.postSigned("/vp/v1/trades", replayable);
        assertThat(replayed.statusCode()).isEqualTo(401);
        assertThat(VpTestClient.json(replayed).get("code").asText()).isEqualTo("REPLAY_DETECTED");

        Map<String, Object> ghostApp = client.signedParams(
                business,
                "ghost_app",
                properties.getAuth().getMerchantKid(),
                System.currentTimeMillis(),
                VpTestClient.randomNonce());
        HttpResponse<String> appResponse = client.postSigned("/vp/v1/trades", ghostApp);
        assertThat(appResponse.statusCode()).isEqualTo(401);
        assertThat(VpTestClient.json(appResponse).get("code").asText()).isEqualTo("APP_NOT_FOUND");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vp_trades", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void cashierPayUsesOneTimeNonceMarksPaidAndDeliversSignedCallback() throws Exception {
        String outTradeNo = "ord_" + unique();
        String tradeNo = createTrade(outTradeNo, 1990L);

        HttpResponse<String> page = client.getPage("/vp/cashier/" + tradeNo);
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("虚拟支付演示环境").contains("¥19.90").contains(tradeNo);
        String formNonce = extractNonce(page.body());

        HttpResponse<String> pay = client.postForm("/vp/cashier/" + tradeNo + "/pay", "nonce=" + formNonce);
        assertThat(pay.statusCode()).isEqualTo(200);
        assertThat(pay.body()).contains("支付成功");
        Map<String, Object> tradeRow =
                jdbc.queryForMap("SELECT status, paid_at FROM vp_trades WHERE trade_no = ?", tradeNo);
        assertThat(tradeRow.get("status")).isEqualTo("PAID");
        assertThat(tradeRow.get("paid_at")).isNotNull();

        HttpResponse<String> replayNonce = client.postForm("/vp/cashier/" + tradeNo + "/pay", "nonce=" + formNonce);
        assertThat(replayNonce.statusCode()).isEqualTo(400);
        assertThat(replayNonce.body()).contains("页面已失效");

        String freshNonce =
                extractNonce(client.getPage("/vp/cashier/" + tradeNo).body());
        HttpResponse<String> alreadyPaid = client.postForm("/vp/cashier/" + tradeNo + "/pay", "nonce=" + freshNonce);
        assertThat(alreadyPaid.statusCode()).isEqualTo(200);
        assertThat(alreadyPaid.body()).contains("交易已支付");

        assertThat(notifyDispatcher.dispatchDue()).isEqualTo(1);
        assertThat(receiver.received()).hasSize(1);
        NotifyReceiver.ReceivedCallback callback = receiver.received().get(0);
        String timestamp = callback.header("X-VP-Timestamp");
        String nonce = callback.header("X-VP-Nonce");
        String signContent = timestamp + "\n" + nonce + "\n" + callback.body();
        assertThat(callback.header("X-VP-Kid")).isEqualTo(properties.getAuth().getPlatformKid());
        assertThat(Rsa2Signer.verify(signContent, callback.header("X-VP-Signature"), platformPublicKey))
                .isTrue();
        JsonNode payload = MAPPER.readTree(callback.body());
        assertThat(payload.get("eventType").asText()).isEqualTo("TRADE_PAID");
        assertThat(payload.get("outTradeNo").asText()).isEqualTo(outTradeNo);
        assertThat(payload.get("amountFen").asLong()).isEqualTo(1990L);
        assertThat(payload.get("tradeNo").asText()).isEqualTo(tradeNo);
        assertThat(payload.get("notifyId").asText()).startsWith("vpnt_");
        Map<String, Object> task = jdbc.queryForMap(
                "SELECT status, attempts, last_http_status FROM vp_notify_tasks WHERE event_type = 'TRADE_PAID'");
        assertThat(task.get("status")).isEqualTo("SUCCESS");
        assertThat(((Number) task.get("attempts")).intValue()).isEqualTo(1);
        assertThat(((Number) task.get("last_http_status")).intValue()).isEqualTo(200);

        HttpResponse<String> query = client.post("/vp/v1/trades/query", Map.of("outTradeNo", outTradeNo));
        assertThat(VpTestClient.json(query).get("data").get("status").asText()).isEqualTo("PAID");
    }

    @Test
    void notifyRetriesOnFailureMovesToDeadAndManualResendRecovers() throws Exception {
        receiver.enqueueResponse(500, "boom");
        String tradeA = createPaidTrade("ord_" + unique(), 500L);
        assertThat(notifyDispatcher.dispatchDue()).isEqualTo(1);
        Map<String, Object> afterFirst = jdbc.queryForMap(
                "SELECT status, attempts, last_http_status FROM vp_notify_tasks WHERE trade_no = ?", tradeA);
        assertThat(afterFirst.get("status")).isEqualTo("PENDING");
        assertThat(((Number) afterFirst.get("attempts")).intValue()).isEqualTo(1);
        assertThat(((Number) afterFirst.get("last_http_status")).intValue()).isEqualTo(500);
        assertThat(notifyDispatcher.dispatchDue()).isEqualTo(1);
        Map<String, Object> afterSecond =
                jdbc.queryForMap("SELECT status, attempts FROM vp_notify_tasks WHERE trade_no = ?", tradeA);
        assertThat(afterSecond.get("status")).isEqualTo("SUCCESS");
        assertThat(((Number) afterSecond.get("attempts")).intValue()).isEqualTo(2);
        assertThat(receiver.received()).hasSize(2);

        receiver.reset();
        receiver.setFallback(500, "always failing");
        String tradeB = createPaidTrade("ord_" + unique(), 600L);
        for (int i = 0; i < 12; i++) {
            notifyDispatcher.dispatchDue();
        }
        Map<String, Object> dead =
                jdbc.queryForMap("SELECT notify_id, status, attempts FROM vp_notify_tasks WHERE trade_no = ?", tradeB);
        assertThat(dead.get("status")).isEqualTo("DEAD");
        assertThat(((Number) dead.get("attempts")).intValue()).isEqualTo(10);
        assertThat(receiver.received()).hasSize(10);
        String deadNotifyId = (String) dead.get("notify_id");

        HttpResponse<String> resendUnknown = client.post("/vp/v1/notify/resend", Map.of("notifyId", "vpnt_missing"));
        assertThat(resendUnknown.statusCode()).isEqualTo(409);
        assertThat(VpTestClient.json(resendUnknown).get("code").asText()).isEqualTo("NOTIFY_NOT_RESENDABLE");

        receiver.reset();
        HttpResponse<String> resend = client.post("/vp/v1/notify/resend", Map.of("notifyId", deadNotifyId));
        assertThat(resend.statusCode()).isEqualTo(200);
        assertThat(VpTestClient.json(resend).get("data").get("status").asText()).isEqualTo("PENDING");
        assertThat(notifyDispatcher.dispatchDue()).isEqualTo(1);
        assertThat(receiver.received()).hasSize(1);
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM vp_notify_tasks WHERE notify_id = ?", String.class, deadNotifyId))
                .isEqualTo("SUCCESS");
        int pending = notifyTaskRepository.countPending();
        assertThat(pending).isZero();
    }

    @Test
    void closeRulesExpiredCashierAndPaidCannotBeClosed() throws Exception {
        String closedNo = "ord_" + unique();
        String closedTradeNo = createTrade(closedNo, 300L);
        HttpResponse<String> close = client.post("/vp/v1/trades/close", Map.of("outTradeNo", closedNo));
        assertThat(close.statusCode()).isEqualTo(200);
        assertThat(VpTestClient.json(close).get("data").get("status").asText()).isEqualTo("CLOSED");
        HttpResponse<String> closeAgain = client.post("/vp/v1/trades/close", Map.of("outTradeNo", closedNo));
        assertThat(VpTestClient.json(closeAgain).get("data").get("status").asText())
                .isEqualTo("CLOSED");
        assertThat(notifyDispatcher.dispatchDue()).isEqualTo(1);
        assertThat(receiver.received()).hasSize(1);
        assertThat(MAPPER.readTree(receiver.received().get(0).body())
                        .get("eventType")
                        .asText())
                .isEqualTo("TRADE_CLOSED");
        String closedNonce =
                extractNonce(client.getPage("/vp/cashier/" + closedTradeNo).body());
        HttpResponse<String> payClosed =
                client.postForm("/vp/cashier/" + closedTradeNo + "/pay", "nonce=" + closedNonce);
        assertThat(payClosed.statusCode()).isEqualTo(409);
        assertThat(payClosed.body()).contains("交易已关闭");

        String expiredNo = "ord_" + unique();
        String expiredTradeNo = createTrade(expiredNo, 300L);
        String expiredNonce =
                extractNonce(client.getPage("/vp/cashier/" + expiredTradeNo).body());
        jdbc.update(
                "UPDATE vp_trades SET expire_at = ? WHERE trade_no = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(60)),
                expiredTradeNo);
        HttpResponse<String> payExpired =
                client.postForm("/vp/cashier/" + expiredTradeNo + "/pay", "nonce=" + expiredNonce);
        assertThat(payExpired.statusCode()).isEqualTo(409);
        assertThat(payExpired.body()).contains("交易已过期");
        assertThat(jdbc.queryForObject("SELECT status FROM vp_trades WHERE trade_no = ?", String.class, expiredTradeNo))
                .isEqualTo("CREATED");
        HttpResponse<String> expiredPage = client.getPage("/vp/cashier/" + expiredTradeNo);
        assertThat(expiredPage.body()).contains("交易已过期");

        String paidNo = "ord_" + unique();
        createPaidTrade(paidNo, 300L);
        HttpResponse<String> closePaid = client.post("/vp/v1/trades/close", Map.of("outTradeNo", paidNo));
        assertThat(closePaid.statusCode()).isEqualTo(409);
        assertThat(VpTestClient.json(closePaid).get("code").asText()).isEqualTo("TRADE_ALREADY_PAID");

        HttpResponse<String> unknown = client.post("/vp/v1/trades/close", Map.of("outTradeNo", "ord_missing"));
        assertThat(unknown.statusCode()).isEqualTo(404);
        assertThat(VpTestClient.json(unknown).get("code").asText()).isEqualTo("TRADE_NOT_FOUND");
    }

    @Test
    void refundFlowIsIdempotentGuardedByPaidAmountAndDeliversCallback() throws Exception {
        String unpaidNo = "ord_" + unique();
        createTrade(unpaidNo, 1000L);
        HttpResponse<String> unpaidRefund = client.post(
                "/vp/v1/refunds",
                Map.of(
                        "outRefundNo",
                        "rf_" + unique(),
                        "outTradeNo",
                        unpaidNo,
                        "refundAmountFen",
                        100L,
                        "reason",
                        "x"));
        assertThat(unpaidRefund.statusCode()).isEqualTo(409);
        assertThat(VpTestClient.json(unpaidRefund).get("code").asText()).isEqualTo("TRADE_NOT_PAID");

        String outTradeNo = "ord_" + unique();
        createPaidTrade(outTradeNo, 1000L);
        notifyDispatcher.dispatchDue();
        receiver.reset();

        String refundNoA = "rf_" + unique();
        Map<String, Object> firstRefund =
                Map.of("outRefundNo", refundNoA, "outTradeNo", outTradeNo, "refundAmountFen", 400L, "reason", "未使用");
        HttpResponse<String> first = client.post("/vp/v1/refunds", firstRefund);
        assertThat(first.statusCode()).isEqualTo(200);
        JsonNode firstData = VpTestClient.json(first).get("data");
        assertThat(firstData.get("status").asText()).isEqualTo("PROCESSING");
        String providerRefundNo = firstData.get("refundNo").asText();
        assertThat(providerRefundNo).startsWith("vpr_");

        HttpResponse<String> replay = client.post("/vp/v1/refunds", firstRefund);
        assertThat(VpTestClient.json(replay).get("data").get("refundNo").asText())
                .isEqualTo(providerRefundNo);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vp_refund_trades", Integer.class))
                .isEqualTo(1);

        HttpResponse<String> amountMismatch = client.post(
                "/vp/v1/refunds",
                Map.of("outRefundNo", refundNoA, "outTradeNo", outTradeNo, "refundAmountFen", 300L, "reason", "未使用"));
        assertThat(amountMismatch.statusCode()).isEqualTo(409);
        assertThat(VpTestClient.json(amountMismatch).get("code").asText()).isEqualTo("REFUND_EXISTS_AMOUNT_MISMATCH");

        HttpResponse<String> exceeds = client.post(
                "/vp/v1/refunds",
                Map.of(
                        "outRefundNo",
                        "rf_" + unique(),
                        "outTradeNo",
                        outTradeNo,
                        "refundAmountFen",
                        700L,
                        "reason",
                        "x"));
        assertThat(exceeds.statusCode()).isEqualTo(409);
        assertThat(VpTestClient.json(exceeds).get("code").asText()).isEqualTo("REFUND_EXCEEDS_PAID_AMOUNT");

        HttpResponse<String> queried = client.post("/vp/v1/refunds/query", Map.of("outRefundNo", refundNoA));
        assertThat(queried.statusCode()).isEqualTo(200);
        assertThat(VpTestClient.json(queried).get("data").get("status").asText())
                .isEqualTo("SUCCESS");
        HttpResponse<String> queriedAgain = client.post("/vp/v1/refunds/query", Map.of("outRefundNo", refundNoA));
        assertThat(VpTestClient.json(queriedAgain).get("data").get("status").asText())
                .isEqualTo("SUCCESS");

        assertThat(notifyDispatcher.dispatchDue()).isEqualTo(1);
        assertThat(receiver.received()).hasSize(1);
        JsonNode refundCallback = MAPPER.readTree(receiver.received().get(0).body());
        assertThat(refundCallback.get("eventType").asText()).isEqualTo("REFUND_SUCCESS");
        assertThat(refundCallback.get("refundAmountFen").asLong()).isEqualTo(400L);
        assertThat(refundCallback.get("refundNo").asText()).isEqualTo(providerRefundNo);
        assertThat(refundCallback.get("outRefundNo").asText()).isEqualTo(refundNoA);

        String refundNoB = "rf_" + unique();
        HttpResponse<String> secondRefund = client.post(
                "/vp/v1/refunds",
                Map.of("outRefundNo", refundNoB, "outTradeNo", outTradeNo, "refundAmountFen", 600L, "reason", "余下"));
        assertThat(secondRefund.statusCode()).isEqualTo(200);
        assertThat(client.post("/vp/v1/refunds/query", Map.of("outRefundNo", refundNoB))
                        .body())
                .contains("SUCCESS");
        HttpResponse<String> overRemaining = client.post(
                "/vp/v1/refunds",
                Map.of(
                        "outRefundNo",
                        "rf_" + unique(),
                        "outTradeNo",
                        outTradeNo,
                        "refundAmountFen",
                        1L,
                        "reason",
                        "x"));
        assertThat(overRemaining.statusCode()).isEqualTo(409);
        assertThat(VpTestClient.json(overRemaining).get("code").asText()).isEqualTo("REFUND_EXCEEDS_PAID_AMOUNT");
    }

    @Test
    void dailyBillListsTradesRefundsAndChecksumRecomputes() throws Exception {
        String outTradeNoA = "ord_" + unique();
        createPaidTrade(outTradeNoA, 100L);
        String outTradeNoB = "ord_" + unique();
        String tradeNoB = createPaidTrade(outTradeNoB, 250L);
        String refundNo = "rf_" + unique();
        client.post(
                "/vp/v1/refunds",
                Map.of("outRefundNo", refundNo, "outTradeNo", outTradeNoB, "refundAmountFen", 50L, "reason", "部分"));
        client.post("/vp/v1/refunds/query", Map.of("outRefundNo", refundNo));
        notifyDispatcher.dispatchDue();

        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        HttpResponse<String> bill = client.getBill(today.toString());
        assertThat(bill.statusCode()).isEqualTo(200);
        JsonNode data = VpTestClient.json(bill).get("data");
        JsonNode content = data.get("content");
        assertThat(content.get("billDate").asText()).isEqualTo(today.toString());
        assertThat(content.get("trades")).hasSize(2);
        assertThat(content.get("refunds")).hasSize(1);
        assertThat(content.get("refunds").get(0).get("outRefundNo").asText()).isEqualTo(refundNo);
        assertThat(content.get("refunds").get(0).get("status").asText()).isEqualTo("SUCCESS");
        assertThat(content.get("refunds").get(0).get("tradeNo").asText()).isEqualTo(tradeNoB);
        assertThat(content.toString()).contains(outTradeNoA).contains(outTradeNoB);

        String checksum = data.get("checksum").asText();
        assertThat(checksum).hasSize(64);
        ObjectNode canonical = MAPPER.createObjectNode();
        canonical.put("billDate", content.get("billDate").asText());
        canonical.set("trades", content.get("trades"));
        canonical.set("refunds", content.get("refunds"));
        String expected = sha256Hex(MAPPER.writeValueAsString(canonical));
        assertThat(checksum).isEqualTo(expected);
        assertThat(jdbc.queryForObject(
                        "SELECT checksum FROM vp_bills WHERE bill_date = ?",
                        String.class,
                        java.sql.Date.valueOf(today)))
                .isEqualTo(checksum);
    }

    private String createTrade(String outTradeNo, long amountFen) throws Exception {
        HttpResponse<String> response =
                client.post("/vp/v1/trades", tradeRequest(outTradeNo, amountFen, receiver.notifyUrl()));
        assertThat(response.statusCode()).isEqualTo(200);
        return VpTestClient.json(response).get("data").get("tradeNo").asText();
    }

    private String createPaidTrade(String outTradeNo, long amountFen) throws Exception {
        String tradeNo = createTrade(outTradeNo, amountFen);
        String nonce = extractNonce(client.getPage("/vp/cashier/" + tradeNo).body());
        HttpResponse<String> pay = client.postForm("/vp/cashier/" + tradeNo + "/pay", "nonce=" + nonce);
        assertThat(pay.statusCode()).isEqualTo(200);
        assertThat(pay.body()).contains("支付成功");
        return tradeNo;
    }

    private static Map<String, Object> tradeRequest(String outTradeNo, long amountFen, String notifyUrl) {
        Map<String, Object> business = new LinkedHashMap<>();
        business.put("outTradeNo", outTradeNo);
        business.put("amountFen", amountFen);
        business.put("subject", "BookFriend 额度包");
        business.put("notifyUrl", notifyUrl);
        business.put("expireAt", Instant.now().plusSeconds(600).toString());
        return business;
    }

    private static String extractNonce(String html) {
        Matcher matcher = NONCE_PATTERN.matcher(html);
        assertThat(matcher.find()).isTrue();
        return matcher.group(1);
    }

    private static String unique() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String sha256Hex(String value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
