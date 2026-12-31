package com.bookfriend.virtualpay;

import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.virtualpay.config.VirtualPayProperties;
import com.bookfriend.virtualpay.crypto.PemSupport;
import com.bookfriend.virtualpay.crypto.Rsa2Signer;
import com.bookfriend.virtualpay.service.NotifyDispatcher;
import com.bookfriend.virtualpay.support.NotifyReceiver;
import com.bookfriend.virtualpay.support.VpTestClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpResponse;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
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

/** Black-box tests for auto-renew agreements: cashier signing, merchant debit, cancellation. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AgreementIntegrationTest {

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

    @org.springframework.beans.factory.annotation.Value("${bf.virtualpay.test-only.merchant-private-key}")
    String merchantPrivateKeyBase64;

    private VpTestClient client;
    private PublicKey platformPublicKey;
    private NotifyReceiver receiver;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM vp_notify_tasks");
        jdbc.update("DELETE FROM vp_refund_trades");
        jdbc.update("DELETE FROM vp_trades");
        jdbc.update("DELETE FROM vp_agreements");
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
    void cashierCheckboxSignsAgreementAndCallbackCarriesAgreementNo() throws Exception {
        String outTradeNo = "ord_" + unique();
        String tradeNo = createTradeWithAutoRenew(outTradeNo, "reader-1001");
        HttpResponse<String> page = client.getPage("/vp/cashier/" + tradeNo);
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("name=\"signAgreement\"").contains("开通自动续费");

        String nonce = extractNonce(page.body());
        HttpResponse<String> pay =
                client.postForm("/vp/cashier/" + tradeNo + "/pay", "nonce=" + nonce + "&signAgreement=on");
        assertThat(pay.statusCode()).isEqualTo(200);
        assertThat(pay.body()).contains("支付成功").contains("开通自动续费");
        Map<String, Object> agreementRow = jdbc.queryForMap(
                "SELECT agreement_no, app_id, out_user_id, status, cancelled_at FROM vp_agreements WHERE out_user_id = ?",
                "reader-1001");
        String agreementNo = (String) agreementRow.get("agreement_no");
        assertThat(agreementNo).startsWith("vpa_");
        assertThat(agreementRow.get("status")).isEqualTo("SIGNED");
        assertThat(agreementRow.get("cancelled_at")).isNull();
        assertThat(agreementRow.get("app_id")).isEqualTo(properties.getAuth().getAppId());
        assertThat(jdbc.queryForObject("SELECT agreement_no FROM vp_trades WHERE trade_no = ?", String.class, tradeNo))
                .isEqualTo(agreementNo);

        // A lost callback is repaired by merchant query: the signed agreement must be visible there too.
        HttpResponse<String> query = client.post("/vp/v1/trades/query", Map.of("outTradeNo", outTradeNo));
        assertThat(query.statusCode()).isEqualTo(200);
        JsonNode queried = VpTestClient.json(query).get("data");
        assertThat(queried.get("status").asText()).isEqualTo("PAID");
        assertThat(queried.get("agreementNo").asText()).isEqualTo(agreementNo);

        assertThat(notifyDispatcher.dispatchDue()).isEqualTo(1);
        assertThat(receiver.received()).hasSize(1);
        NotifyReceiver.ReceivedCallback callback = receiver.received().get(0);
        assertThat(Rsa2Signer.verify(
                        callback.header("X-VP-Timestamp") + "\n" + callback.header("X-VP-Nonce") + "\n"
                                + callback.body(),
                        callback.header("X-VP-Signature"),
                        platformPublicKey))
                .isTrue();
        JsonNode payload = MAPPER.readTree(callback.body());
        assertThat(payload.get("eventType").asText()).isEqualTo("TRADE_PAID");
        assertThat(payload.get("outTradeNo").asText()).startsWith("ord_");
        assertThat(payload.get("agreementNo").asText()).isEqualTo(agreementNo);
    }

    @Test
    void uncheckedCashierBoxPaysWithoutSigningAgreement() throws Exception {
        String outTradeNo = "ord_" + unique();
        String tradeNo = createTradeWithAutoRenew(outTradeNo, "reader-1002");
        String nonce = extractNonce(client.getPage("/vp/cashier/" + tradeNo).body());
        HttpResponse<String> pay = client.postForm("/vp/cashier/" + tradeNo + "/pay", "nonce=" + nonce);
        assertThat(pay.statusCode()).isEqualTo(200);
        assertThat(pay.body()).contains("支付成功").doesNotContain("开通自动续费");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM vp_agreements", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT agreement_no FROM vp_trades WHERE trade_no = ?", String.class, tradeNo))
                .isNull();
        HttpResponse<String> query = client.post("/vp/v1/trades/query", Map.of("outTradeNo", outTradeNo));
        assertThat(query.statusCode()).isEqualTo(200);
        assertThat(VpTestClient.json(query).get("data").get("agreementNo").isNull())
                .isTrue();
        assertThat(notifyDispatcher.dispatchDue()).isEqualTo(1);
        JsonNode payload = MAPPER.readTree(receiver.received().get(0).body());
        assertThat(payload.get("eventType").asText()).isEqualTo("TRADE_PAID");
        assertThat(payload.has("agreementNo")).isFalse();
    }

    @Test
    void debitOnSignedAgreementCreatesPaidTradeDeliversCallbackAndIsIdempotent() throws Exception {
        String agreementNo = signAgreement("reader-1003");
        String outTradeNo = "renew_" + unique();
        Map<String, Object> debit = debitRequest(agreementNo, outTradeNo, 1990L);

        HttpResponse<String> first = client.post("/vp/v1/agreements/debit", debit);
        assertThat(first.statusCode()).isEqualTo(200);
        JsonNode data = VpTestClient.json(first).get("data");
        String tradeNo = data.get("tradeNo").asText();
        assertThat(tradeNo).startsWith("vpt_");
        assertThat(data.get("status").asText()).isEqualTo("PAID");
        assertThat(data.get("outTradeNo").asText()).isEqualTo(outTradeNo);
        assertThat(data.get("paidAt").isNull()).isFalse();
        Map<String, Object> tradeRow = jdbc.queryForMap(
                "SELECT status, paid_at, agreement_no, amount_fen FROM vp_trades WHERE trade_no = ?", tradeNo);
        assertThat(tradeRow.get("status")).isEqualTo("PAID");
        assertThat(tradeRow.get("paid_at")).isNotNull();
        assertThat(tradeRow.get("agreement_no")).isEqualTo(agreementNo);
        assertThat(((Number) tradeRow.get("amount_fen")).longValue()).isEqualTo(1990L);

        HttpResponse<String> replay = client.post("/vp/v1/agreements/debit", debit);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(VpTestClient.json(replay).get("data").get("tradeNo").asText())
                .isEqualTo(tradeNo);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM vp_notify_tasks WHERE event_type = 'TRADE_PAID' AND status = 'PENDING'",
                        Integer.class))
                .isEqualTo(1);

        HttpResponse<String> mismatch =
                client.post("/vp/v1/agreements/debit", debitRequest(agreementNo, outTradeNo, 2990L));
        assertThat(mismatch.statusCode()).isEqualTo(409);
        assertThat(VpTestClient.json(mismatch).get("code").asText()).isEqualTo("TRADE_EXISTS_AMOUNT_MISMATCH");

        assertThat(notifyDispatcher.dispatchDue()).isEqualTo(1);
        assertThat(receiver.received()).hasSize(1);
        NotifyReceiver.ReceivedCallback callback = receiver.received().get(0);
        assertThat(Rsa2Signer.verify(
                        callback.header("X-VP-Timestamp") + "\n" + callback.header("X-VP-Nonce") + "\n"
                                + callback.body(),
                        callback.header("X-VP-Signature"),
                        platformPublicKey))
                .isTrue();
        JsonNode payload = MAPPER.readTree(callback.body());
        assertThat(payload.get("eventType").asText()).isEqualTo("TRADE_PAID");
        assertThat(payload.get("outTradeNo").asText()).isEqualTo(outTradeNo);
        assertThat(payload.get("amountFen").asLong()).isEqualTo(1990L);
        assertThat(payload.get("agreementNo").asText()).isEqualTo(agreementNo);
    }

    @Test
    void cancelledAgreementRejectsDebitAndCancelIsIdempotent() throws Exception {
        String agreementNo = signAgreement("reader-1004");

        HttpResponse<String> cancel = client.post("/vp/v1/agreements/cancel", Map.of("agreementNo", agreementNo));
        assertThat(cancel.statusCode()).isEqualTo(200);
        JsonNode cancelled = VpTestClient.json(cancel).get("data");
        assertThat(cancelled.get("status").asText()).isEqualTo("CANCELLED");
        String cancelledAt = cancelled.get("cancelledAt").asText();
        assertThat(cancelledAt).isNotBlank();

        HttpResponse<String> secondCancel = client.post("/vp/v1/agreements/cancel", Map.of("agreementNo", agreementNo));
        assertThat(secondCancel.statusCode()).isEqualTo(200);
        assertThat(VpTestClient.json(secondCancel)
                        .get("data")
                        .get("cancelledAt")
                        .asText())
                .isEqualTo(cancelledAt);

        String rejectedOutTradeNo = "renew_" + unique();
        HttpResponse<String> debit =
                client.post("/vp/v1/agreements/debit", debitRequest(agreementNo, rejectedOutTradeNo, 1990L));
        assertThat(debit.statusCode()).isEqualTo(409);
        assertThat(VpTestClient.json(debit).get("code").asText()).isEqualTo("AGREEMENT_NOT_ACTIVE");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM vp_trades WHERE out_trade_no = ?", Integer.class, rejectedOutTradeNo))
                .isZero();

        HttpResponse<String> query = client.post("/vp/v1/agreements/query", Map.of("agreementNo", agreementNo));
        assertThat(query.statusCode()).isEqualTo(200);
        assertThat(VpTestClient.json(query).get("data").get("status").asText()).isEqualTo("CANCELLED");

        HttpResponse<String> missing =
                client.post("/vp/v1/agreements/debit", debitRequest("vpa_does_not_exist", "renew_" + unique(), 100L));
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(VpTestClient.json(missing).get("code").asText()).isEqualTo("AGREEMENT_NOT_FOUND");
    }

    @Test
    void agreementDebitAndCancelRejectTamperedSignature() throws Exception {
        String agreementNo = signAgreement("reader-1005");
        String tamperedOutTradeNo = "renew_" + unique();
        Map<String, Object> business = new LinkedHashMap<>();
        business.put("agreementNo", agreementNo);
        business.put("outTradeNo", tamperedOutTradeNo);
        business.put("amountFen", 1990L);
        business.put("subject", "BookFriend 月卡续费");
        business.put("notifyUrl", receiver.notifyUrl());
        Map<String, Object> params = client.signedParams(
                business,
                properties.getAuth().getAppId(),
                properties.getAuth().getMerchantKid(),
                System.currentTimeMillis(),
                VpTestClient.randomNonce());
        params.put("amountFen", 1L);
        HttpResponse<String> tampered = client.postSigned("/vp/v1/agreements/debit", params);
        assertThat(tampered.statusCode()).isEqualTo(401);
        assertThat(VpTestClient.json(tampered).get("code").asText()).isEqualTo("SIGNATURE_INVALID");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM vp_trades WHERE out_trade_no = ?", Integer.class, tamperedOutTradeNo))
                .isZero();
    }

    private String createTradeWithAutoRenew(String outTradeNo, String outUserId) throws Exception {
        Map<String, Object> business = new LinkedHashMap<>();
        business.put("outTradeNo", outTradeNo);
        business.put("amountFen", 1990L);
        business.put("subject", "BookFriend 月卡");
        business.put("notifyUrl", receiver.notifyUrl());
        business.put("outUserId", outUserId);
        business.put("expireAt", Instant.now().plusSeconds(600).toString());
        HttpResponse<String> created = client.post("/vp/v1/trades", business);
        assertThat(created.statusCode()).isEqualTo(200);
        return VpTestClient.json(created).get("data").get("tradeNo").asText();
    }

    private String signAgreement(String outUserId) throws Exception {
        String tradeNo = createTradeWithAutoRenew("ord_" + unique(), outUserId);
        String nonce = extractNonce(client.getPage("/vp/cashier/" + tradeNo).body());
        HttpResponse<String> pay =
                client.postForm("/vp/cashier/" + tradeNo + "/pay", "nonce=" + nonce + "&signAgreement=on");
        assertThat(pay.statusCode()).isEqualTo(200);
        // Drain the signing purchase callback so later assertions observe only the debit flow.
        notifyDispatcher.dispatchDue();
        receiver.reset();
        return jdbc.queryForObject(
                "SELECT agreement_no FROM vp_agreements WHERE out_user_id = ?", String.class, outUserId);
    }

    private Map<String, Object> debitRequest(String agreementNo, String outTradeNo, long amountFen) {
        Map<String, Object> business = new LinkedHashMap<>();
        business.put("agreementNo", agreementNo);
        business.put("outTradeNo", outTradeNo);
        business.put("amountFen", amountFen);
        business.put("subject", "BookFriend 月卡续费");
        business.put("notifyUrl", receiver.notifyUrl());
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
}
