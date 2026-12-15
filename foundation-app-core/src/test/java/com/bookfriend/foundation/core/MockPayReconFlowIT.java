package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.core.recon.MockPayReconReport;
import com.bookfriend.foundation.core.recon.MockPayReconciliationService;
import com.bookfriend.foundation.payment.channel.ChannelCallbackDeliverySnapshot;
import com.bookfriend.foundation.payment.channel.ChannelPaymentSnapshot;
import com.bookfriend.foundation.payment.channel.ChannelReconPage;
import com.bookfriend.foundation.payment.channel.ChannelRefundSnapshot;
import com.bookfriend.foundation.payment.channel.PaymentChannelClient;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest(properties = {
        "bookfriend.payment.channel.mode=recon-it",
        "bookfriend.payment.callback.poll-ms=3600000",
        "bookfriend.payment.refund.dispatch-poll-ms=3600000",
        "bookfriend.payment.refund.query-poll-ms=3600000"
})
@AutoConfigureMockMvc
@Testcontainers
class MockPayReconFlowIT {

    static final Path UPLOAD_DIR;
    private static final String PREFIX = "ITRECON";

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-recon-uploads-");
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
    private JdbcTemplate jdbc;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private MockPayReconciliationService recon;

    @MockitoBean
    private PaymentChannelClient channel;

    private long nextOrderId = 900_000L;

    @BeforeEach
    void resetData() {
        jdbc.update("DELETE FROM mockpay_recon_reports");
        jdbc.update("DELETE FROM pay_callbacks WHERE payment_no LIKE ?", PREFIX + "%");
        jdbc.update("DELETE FROM pay_refunds WHERE refund_no LIKE ?", PREFIX + "%");
        jdbc.update("DELETE FROM pay_payments WHERE payment_no LIKE ?", PREFIX + "%");
        nextOrderId = 900_000L;
        when(channel.reconPayments(anyLong(), anyLong(), anyInt()))
                .thenReturn(new ChannelReconPage<>(List.of(), null));
        when(channel.reconRefunds(anyLong(), anyLong(), anyInt()))
                .thenReturn(new ChannelReconPage<>(List.of(), null));
        when(channel.reconCallbacks(anyLong(), anyLong(), anyInt()))
                .thenReturn(new ChannelReconPage<>(List.of(), null));
    }

    @Test
    void consistentFlowRunsThroughAdminApiAndPersistsReport() throws Exception {
        LocalDateTime cutover = cutover();
        LocalDateTime afterCutover = cutover.plusSeconds(30);
        String admin = tokenFor("reconadmin1", "ADMIN");
        String support = tokenFor("reconsupport1", "SUPPORT");
        String user = tokenFor("reconuser1", null);

        long paymentId = insertPayment(PREFIX + "-P-OK", 700, "SUCCEEDED", PREFIX + "-T-OK",
                PREFIX + "-C-OK", afterCutover);
        insertPayment(PREFIX + "-P-LEGACY", 500, "SUCCEEDED", PREFIX + "-T-LEG", null,
                cutover.minusDays(1));
        insertPayment(PREFIX + "-P-INFLIGHT", 700, "INITIATED", null, null,
                afterCutover);
        insertRefund(PREFIX + "-R-OK", paymentId, 100, "SUCCEEDED", PREFIX + "-CR-OK",
                afterCutover);
        insertCallback(PREFIX + "-P-OK", PREFIX + "-T-OK", sha("A"), "PROCESSED",
                afterCutover);

        String channelNo = PREFIX + "-C-OK";
        String merchantNo = PREFIX + "-P-OK";
        String externalTxn = PREFIX + "-T-OK";
        String refundNo = PREFIX + "-R-OK";
        when(channel.reconPayments(0L, 0L, 200)).thenReturn(new ChannelReconPage<>(
                List.of(channelPayment(1, channelNo, merchantNo, 700, "PAID", externalTxn)), null));
        when(channel.reconRefunds(0L, 0L, 200)).thenReturn(new ChannelReconPage<>(
                List.of(channelRefund(1, PREFIX + "-CR-OK", refundNo, channelNo, 100,
                        "SUCCEEDED")), null));
        when(channel.reconCallbacks(anyLong(), eq(0L), eq(200))).thenReturn(
                new ChannelReconPage<>(List.of(
                        delivery(1, PREFIX + "-E1", merchantNo, externalTxn, sha("A"),
                                "DELIVERED"),
                        delivery(2, PREFIX + "-E1", merchantNo, externalTxn, sha("A"),
                                "DELIVERED")), null));

        double mismatchBefore = mismatchCounter();
        String body = mvc.perform(post("/api/admin/payments/mockpay-recon/run")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scope\":\"manual\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OK"))
                .andExpect(jsonPath("$.scope").value("manual"))
                .andExpect(jsonPath("$.mismatchCount").value(0))
                .andExpect(jsonPath("$.checks.length()").value(16))
                .andExpect(jsonPath("$.diffJson").isString())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long reportId = ((Number) JsonPath.read(body, "$.id")).longValue();
        assertEquals(1L, checkActual(body, "legacyPaymentsIgnored"));
        assertEquals(1L, checkActual(body, "callbackDuplicateDeliveries"));
        assertTrue(checkOk(body, "paymentMissingCore"));
        assertTrue(checkOk(body, "callbackMissing"));
        assertTrue(checkOk(body, "callbackDead"));
        assertEquals(mismatchBefore, mismatchCounter(), 0.0001);

        Map<String, Object> row = jdbc.queryForMap("""
                SELECT id, scope, status, diff_json FROM mockpay_recon_reports
                ORDER BY id DESC LIMIT 1
                """);
        assertEquals(reportId, ((Number) row.get("id")).longValue());
        assertEquals("manual", row.get("scope"));
        assertEquals("OK", row.get("status"));
        String diffJson = (String) row.get("diff_json");
        assertTrue(diffJson.contains("\"scope\":\"manual\""));
        assertTrue(diffJson.contains("\"cutoverSource\":\"flyway\""));
        assertTrue(diffJson.contains("\"cutoverAt\":\"" + cutover + "\""));
        assertEquals(-1, diffJson.indexOf("\"ok\":false"));

        assertEquals(1.0, metrics.get("bookfriend_mockpay_recon_ok").gauge().value());
        assertEquals(0.0, metrics.get("mockpay_recon_mismatch").gauge().value());

        mvc.perform(get("/api/admin/payments/mockpay-recon/latest")
                        .header("Authorization", "Bearer " + support))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(reportId))
                .andExpect(jsonPath("$.status").value("OK"))
                .andExpect(jsonPath("$.checks").isArray());
        mvc.perform(get("/api/admin/payments/mockpay-recon/reports/" + reportId)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.checks[0].name").value("paymentMissingCore"))
                .andExpect(jsonPath("$.diffJson").isString());
        mvc.perform(get("/api/admin/payments/mockpay-recon/reports?limit=20")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.limit").value(20))
                .andExpect(jsonPath("$.items[0].id").value(reportId))
                .andExpect(jsonPath("$.items[0].status").value("OK"))
                .andExpect(jsonPath("$.items[0].mismatchChecks.length()").value(0));
        mvc.perform(get("/api/admin/payments/mockpay-recon/reports/999999")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        mvc.perform(get("/api/admin/payments/mockpay-recon/latest")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/payments/mockpay-recon/latest"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/payments/mockpay-recon/run")
                        .header("Authorization", "Bearer " + support))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/payments/mockpay-recon/run")
                        .header("Authorization", "Bearer " + user))
                .andExpect(status().isForbidden());
    }

    @Test
    void tamperedPaymentAndRefundDataProducesMismatch() throws Exception {
        LocalDateTime cutover = cutover();
        LocalDateTime afterCutover = cutover.plusSeconds(30);
        String admin = tokenFor("reconadmin2", "ADMIN");

        long paymentAmount = insertPayment(PREFIX + "-P-AMT", 701, "SUCCEEDED",
                PREFIX + "-T-AMT", PREFIX + "-C-AMT", afterCutover);
        long paymentStatus = insertPayment(PREFIX + "-P-ST", 700, "FAILED", null,
                PREFIX + "-C-ST", afterCutover);
        long paymentTxn = insertPayment(PREFIX + "-P-TXN", 700, "SUCCEEDED",
                PREFIX + "-T-TXN-X", PREFIX + "-C-TXN", afterCutover);
        long paymentLinked = insertPayment(PREFIX + "-P-LINKED", 700, "SUCCEEDED",
                PREFIX + "-T-LINKED", PREFIX + "-C-LINKED", afterCutover);
        insertPayment(PREFIX + "-P-MISSINGCH", 700, "SUCCEEDED", PREFIX + "-T-MC",
                PREFIX + "-C-MC", afterCutover);
        long paymentUnlinked = insertPayment(PREFIX + "-P-UNLINKED", 700, "SUCCEEDED",
                PREFIX + "-T-UNL", null, afterCutover);
        long paymentLegacy = insertPayment(PREFIX + "-P-LEGACY", 500, "SUCCEEDED",
                PREFIX + "-T-LEG", null, cutover.minusDays(1));
        long paymentIdle = insertPayment(PREFIX + "-P-IDLE", 700, "INITIATED", null, null,
                afterCutover);
        long paymentIdle2 = insertPayment(PREFIX + "-P-IDLE2", 700, "INITIATED", null, null,
                afterCutover);

        insertRefund(PREFIX + "-R-AMT", paymentAmount, 100, "SUCCEEDED",
                PREFIX + "-CR-AMT", afterCutover);
        insertRefund(PREFIX + "-R-FAIL", paymentStatus, 50, "FAILED", PREFIX + "-CR-FAIL",
                afterCutover);
        insertRefund(PREFIX + "-R-PROC", paymentTxn, 50, "SUCCEEDED", PREFIX + "-CR-PROC",
                afterCutover);
        insertRefund(PREFIX + "-R-MISSINGCH", paymentLinked, 40, "SUCCEEDED",
                PREFIX + "-CR-MISSING", afterCutover);
        insertRefund(PREFIX + "-R-UNLINKED", paymentUnlinked, 30, "SUCCEEDED", null,
                afterCutover);
        insertRefund(PREFIX + "-R-LEGACY", paymentLegacy, 20, "SUCCEEDED", null,
                cutover.minusDays(1));
        insertRefund(PREFIX + "-R-REQ", paymentIdle, 10, "REQUESTED", null, afterCutover);
        insertRefund(PREFIX + "-R-UNKNOWN", paymentIdle2, 10, "UNKNOWN", null, afterCutover);

        when(channel.reconPayments(0L, 0L, 200)).thenReturn(new ChannelReconPage<>(List.of(
                channelPayment(1, PREFIX + "-C-AMT", PREFIX + "-P-AMT", 700, "PAID",
                        PREFIX + "-T-AMT"),
                channelPayment(2, PREFIX + "-C-ST", PREFIX + "-P-ST", 700, "PAID",
                        PREFIX + "-T-ST"),
                channelPayment(3, PREFIX + "-C-TXN", PREFIX + "-P-TXN", 700, "PAID",
                        PREFIX + "-T-TXN"),
                channelPayment(4, PREFIX + "-C-LINKED", PREFIX + "-P-LINKED", 700, "PAID",
                        PREFIX + "-T-LINKED"),
                channelPayment(5, PREFIX + "-C-MISS", PREFIX + "-P-MISS", 700, "PAID",
                        PREFIX + "-T-MISS")), null));
        when(channel.reconRefunds(0L, 0L, 200)).thenReturn(new ChannelReconPage<>(List.of(
                channelRefund(1, PREFIX + "-CR-AMT", PREFIX + "-R-AMT", PREFIX + "-C-AMT", 90,
                        "SUCCEEDED"),
                channelRefund(2, PREFIX + "-CR-FAIL", PREFIX + "-R-FAIL", PREFIX + "-C-ST", 50,
                        "SUCCEEDED"),
                channelRefund(3, PREFIX + "-CR-PROC", PREFIX + "-R-PROC", PREFIX + "-C-TXN", 50,
                        "PROCESSING"),
                channelRefund(4, PREFIX + "-CR-ORPHAN", PREFIX + "-R-ORPHAN",
                        PREFIX + "-C-LINKED", 30, "SUCCEEDED")), null));

        double mismatchBefore = mismatchCounter();
        String body = mvc.perform(post("/api/admin/payments/mockpay-recon/run?scope=daily")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("MISMATCH"))
                .andExpect(jsonPath("$.scope").value("daily"))
                .andExpect(jsonPath("$.mismatchCount").value(9))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertEquals(1L, checkActual(body, "paymentMissingCore"));
        assertEquals(1L, checkActual(body, "paymentAmountMismatch"));
        assertEquals(2L, checkActual(body, "paymentSuccessMismatch"));
        assertEquals(1L, checkActual(body, "paymentSuccessTxnMismatch"));
        assertEquals(1L, checkActual(body, "paymentUnlinkedAfterCutover"));
        assertEquals(1L, checkActual(body, "legacyPaymentsIgnored"));
        assertEquals(1L, checkActual(body, "refundMissingCore"));
        assertEquals(1L, checkActual(body, "refundAmountMismatch"));
        assertEquals(3L, checkActual(body, "refundStateMismatch"));
        assertEquals(1L, checkActual(body, "refundUnlinkedAfterCutover"));
        assertEquals(1L, checkActual(body, "legacyRefundsIgnored"));
        assertEquals(0L, checkActual(body, "callbackMissing"));
        assertEquals(0L, checkActual(body, "callbackDead"));
        assertFalse(checkOk(body, "paymentSuccessMismatch"));
        assertFalse(checkOk(body, "refundStateMismatch"));
        assertTrue(checkOk(body, "legacyPaymentsIgnored"));
        assertTrue(checkOk(body, "legacyRefundsIgnored"));

        String diffJson = (String) JsonPath.read(body, "$.diffJson");
        assertTrue(diffJson.contains("\"paymentNo\":\"" + PREFIX + "-P-AMT\""));
        assertTrue(diffJson.contains("\"refundNo\":\"" + PREFIX + "-R-FAIL\""));
        assertTrue(diffJson.contains("\"reason\":\"CHANNEL_SUCCEEDED_CORE_NOT_SUCCEEDED\""));
        assertTrue(diffJson.contains("\"reason\":\"CHANNEL_REFUND_MISSING\""));
        assertTrue(diffJson.contains("\"reason\":\"CORE_PAYMENT_SUCCEEDED_WITHOUT_CHANNEL_LINK\""));
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT scope, status, diff_json FROM mockpay_recon_reports ORDER BY id DESC LIMIT 1
                """);
        assertEquals("daily", row.get("scope"));
        assertEquals("MISMATCH", row.get("status"));
        assertEquals(mismatchBefore + 1.0, mismatchCounter(), 0.0001);
        assertEquals(0.0, metrics.get("bookfriend_mockpay_recon_ok").gauge().value());
        assertEquals(9.0, metrics.get("mockpay_recon_mismatch").gauge().value());
    }

    @Test
    void tamperedCallbacksProduceMismatch() {
        LocalDateTime afterCutover = cutover().plusSeconds(30);
        String suffix = "-CB";
        String[] paymentNos = {PREFIX + suffix, PREFIX + suffix + "2", PREFIX + suffix + "3",
                PREFIX + suffix + "4", PREFIX + suffix + "6", PREFIX + suffix + "7"};
        String[] txns = {PREFIX + "-T-CB", PREFIX + "-T-CB2", PREFIX + "-T-CB3",
                PREFIX + "-T-CB4", PREFIX + "-T-CROSS", PREFIX + "-T-CB7"};
        List<ChannelPaymentSnapshot> channelPayments = new java.util.ArrayList<>();
        for (int index = 0; index < paymentNos.length; index++) {
            insertPayment(paymentNos[index], 700, "SUCCEEDED", txns[index],
                    PREFIX + "-C-" + (index + 1), afterCutover);
            channelPayments.add(channelPayment(index + 1, PREFIX + "-C-" + (index + 1),
                    paymentNos[index], 700, "PAID", txns[index]));
        }
        insertCallback(paymentNos[1], txns[1], sha("B2X"), "PROCESSED", afterCutover);
        insertCallback(paymentNos[2], txns[2], sha("B3"), "RECEIVED", afterCutover);
        insertCallback(paymentNos[3], txns[3], sha("B4"), "DEAD", afterCutover);
        insertCallback(paymentNos[4], txns[4], sha("B5"), "PROCESSED", afterCutover);

        when(channel.reconPayments(0L, 0L, 200))
                .thenReturn(new ChannelReconPage<>(channelPayments, null));
        when(channel.reconCallbacks(anyLong(), eq(0L), eq(200))).thenReturn(
                new ChannelReconPage<>(List.of(
                        delivery(1, PREFIX + "-E1", paymentNos[0], txns[0], sha("B1"), "DELIVERED"),
                        delivery(2, PREFIX + "-E2", paymentNos[1], txns[1], sha("B2"), "DELIVERED"),
                        delivery(3, PREFIX + "-E3", paymentNos[2], txns[2], sha("B3"), "DELIVERED"),
                        delivery(4, PREFIX + "-E4", paymentNos[3], txns[3], sha("B4"), "DEAD"),
                        delivery(5, PREFIX + "-E5", paymentNos[4], txns[4], sha("B5"),
                                "DELIVERED"),
                        delivery(6, PREFIX + "-E6", paymentNos[5], txns[4], sha("B5"),
                                "DELIVERED")), null));

        double mismatchBefore = mismatchCounter();
        MockPayReconReport report = recon.run("manual");

        assertEquals("MISMATCH", report.status());
        assertEquals("manual", report.scope());
        assertEquals(4, report.mismatchCount());
        assertEquals(3, actual(report, "callbackMissing"));
        assertEquals(1, actual(report, "callbackNotProcessed"));
        assertEquals(1, actual(report, "callbackDead"));
        assertEquals(1, actual(report, "callbackCrossPayment"));
        assertEquals(0, actual(report, "callbackDuplicateDeliveries"));
        assertEquals(0, actual(report, "paymentMissingCore"));
        assertEquals(0, actual(report, "refundStateMismatch"));
        List<Map<String, Object>> cross = detail(report, "callbackCrossPayment");
        assertEquals(1, cross.size());
        assertEquals(txns[4], cross.get(0).get("externalTxnId"));
        assertEquals(List.of(paymentNos[4], paymentNos[5]),
                cross.get(0).get("channelPaymentNos"));
        assertTrue(detail(report, "callbackDead").get(0).get("reason").equals("BOTH_DEAD"));
        assertTrue(report.diffJson().contains("\"paymentNo\":\"" + paymentNos[5] + "\""));
        assertEquals(mismatchBefore + 1.0, mismatchCounter(), 0.0001);
        assertEquals(0.0, metrics.get("bookfriend_mockpay_recon_ok").gauge().value());
        assertEquals(4.0, metrics.get("mockpay_recon_mismatch").gauge().value());

        Map<String, Object> row = jdbc.queryForMap("""
                SELECT scope, status, diff_json FROM mockpay_recon_reports ORDER BY id DESC LIMIT 1
                """);
        assertEquals("manual", row.get("scope"));
        assertEquals("MISMATCH", row.get("status"));
        assertNotNull(recon.latestReport());
        assertEquals(report.id(), recon.latestReport().id());
    }

    @Test
    void channelFailureReturnsHttp200WithMismatchReport() throws Exception {
        String admin = tokenFor("reconadmin4", "ADMIN");
        when(channel.reconPayments(anyLong(), anyLong(), anyInt()))
                .thenThrow(new PaymentChannelException(PaymentChannelException.Kind.TIMEOUT,
                        "支付渠道调用超时", 0));
        double mismatchBefore = mismatchCounter();

        String body = mvc.perform(post("/api/admin/payments/mockpay-recon/run")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scope\":\"manual\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("MISMATCH"))
                .andExpect(jsonPath("$.mismatchCount").value(1))
                .andExpect(jsonPath("$.checks.length()").value(1))
                .andExpect(jsonPath("$.checks[0].name").value("channelCall"))
                .andExpect(jsonPath("$.checks[0].ok").value(false))
                .andExpect(jsonPath("$.checks[0].actual").value("TIMEOUT"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long reportId = ((Number) JsonPath.read(body, "$.id")).longValue();
        assertTrue(((String) JsonPath.read(body, "$.diffJson"))
                .contains("支付渠道调用超时"));
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT status FROM mockpay_recon_reports WHERE id = ?", reportId);
        assertEquals("MISMATCH", row.get("status"));
        assertEquals(mismatchBefore + 1.0, mismatchCounter(), 0.0001);
        assertEquals(0.0, metrics.get("bookfriend_mockpay_recon_ok").gauge().value());
        assertEquals(1.0, metrics.get("mockpay_recon_mismatch").gauge().value());

        mvc.perform(get("/api/admin/payments/mockpay-recon/latest")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(reportId))
                .andExpect(jsonPath("$.status").value("MISMATCH"));
    }

    private LocalDateTime cutover() {
        Long epoch = jdbc.queryForObject("""
                SELECT CAST(UNIX_TIMESTAMP(installed_on) AS SIGNED)
                FROM flyway_schema_history
                WHERE version = '27' AND success = TRUE
                ORDER BY installed_rank LIMIT 1
                """, Long.class);
        assertNotNull(epoch);
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(epoch), ZoneOffset.UTC);
    }

    private long insertPayment(String paymentNo, long amountCents, String status,
                               String externalTxnId, String channelPaymentNo,
                               LocalDateTime createdAt) {
        jdbc.update("""
                INSERT INTO pay_payments
                    (payment_no, order_id, user_id, amount_cents, channel, status,
                     external_txn_id, idempotency_key, version, created_at, updated_at,
                     channel_payment_no)
                VALUES (?, ?, 9001, ?, 'MOCK', ?, ?, ?, 0, ?, ?, ?)
                """, paymentNo, nextOrderId++, amountCents, status, externalTxnId, paymentNo,
                createdAt, createdAt, channelPaymentNo);
        Long id = jdbc.queryForObject("SELECT id FROM pay_payments WHERE payment_no = ?",
                Long.class, paymentNo);
        assertNotNull(id);
        return id;
    }

    private void insertRefund(String refundNo, long paymentId, long amountCents, String status,
                              String channelRefundNo, LocalDateTime createdAt) {
        jdbc.update("""
                INSERT INTO pay_refunds
                    (refund_no, user_id, order_id, payment_id, amount_cents, reason, status,
                     idempotency_key, created_at, updated_at, channel_refund_no, next_query_at)
                VALUES (?, 9001, 9001, ?, ?, 'IT_RECON', ?, ?, ?, ?, ?, ?)
                """, refundNo, paymentId, amountCents, status, refundNo, createdAt, createdAt,
                channelRefundNo, createdAt.plusDays(1));
    }

    private void insertCallback(String paymentNo, String externalTxnId, String payloadSha256,
                                String status, LocalDateTime receivedAt) {
        boolean processed = "PROCESSED".equals(status);
        boolean dead = "DEAD".equals(status);
        jdbc.update("""
                INSERT INTO pay_callbacks
                    (payment_no, external_txn_id, payload_sha256, verified, received_at, applied,
                     status, attempt_count, next_attempt_at, last_error, processed_at, amount_cents,
                     callback_status, updated_at)
                VALUES (?, ?, ?, TRUE, ?, ?, ?, ?, ?, ?, ?, 700, 'SUCCESS', ?)
                """, paymentNo, externalTxnId, payloadSha256, receivedAt, processed, status,
                dead ? 5 : processed ? 1 : 0, processed || dead ? null : receivedAt.plusDays(1),
                dead ? "IT_FORCED_DEAD" : null, processed ? receivedAt : null, receivedAt);
    }

    private String tokenFor(String username, String role) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\","
                + "\"displayName\":\"" + username + "\"}";
        mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
        if (role != null) {
            jdbc.update("UPDATE acct_users SET role = ? WHERE username = ?", role, username);
        }
        String login = "{\"username\":\"" + username + "\",\"password\":\"Password123\"}";
        String response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(login))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }

    private static boolean checkOk(String body, String name) {
        List<Boolean> values = JsonPath.read(body,
                "$.checks[?(@.name=='" + name + "')].ok");
        assertEquals(1, values.size(), "check " + name);
        return values.get(0);
    }

    private static long checkActual(String body, String name) {
        List<Number> values = JsonPath.read(body,
                "$.checks[?(@.name=='" + name + "')].actual");
        assertEquals(1, values.size(), "check " + name);
        return values.get(0).longValue();
    }

    private double mismatchCounter() {
        Counter counter = metrics.find("mockpay_recon_mismatch_total").counter();
        return counter == null ? 0.0 : counter.count();
    }

    private static long actual(MockPayReconReport report, String name) {
        return report.checks().stream().filter(check -> check.name().equals(name))
                .findFirst().map(check -> ((Number) check.actual()).longValue())
                .orElseThrow(() -> new AssertionError("missing check " + name));
    }

    private static List<Map<String, Object>> detail(MockPayReconReport report, String name) {
        return report.checks().stream().filter(check -> check.name().equals(name))
                .findFirst().map(check -> check.detail())
                .orElseThrow(() -> new AssertionError("missing check " + name));
    }

    private static String sha(String value) {
        String base = Integer.toHexString(value.hashCode());
        return (base + "0".repeat(64)).substring(0, 64);
    }

    private static ChannelPaymentSnapshot channelPayment(long id, String channelPaymentNo,
                                                         String merchantPaymentNo, long amountCents,
                                                         String status, String externalTxnId) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        return new ChannelPaymentSnapshot(id, channelPaymentNo, merchantPaymentNo, amountCents,
                status, externalTxnId, null, null, now.minusHours(1), now.minusHours(1));
    }

    private static ChannelRefundSnapshot channelRefund(long id, String channelRefundNo,
                                                       String merchantRefundNo,
                                                       String channelPaymentNo, long amountCents,
                                                       String status) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        return new ChannelRefundSnapshot(id, channelRefundNo, merchantRefundNo, channelPaymentNo,
                amountCents, status, null, null, now.minusHours(1), now.minusHours(1));
    }

    private static ChannelCallbackDeliverySnapshot delivery(long id, String eventId,
                                                            String paymentNo,
                                                            String externalTxnId, String sha256,
                                                            String status) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        return new ChannelCallbackDeliverySnapshot(id, eventId, "PAYMENT_SUCCEEDED", paymentNo,
                externalTxnId, sha256, status, 1, now.minusHours(1), now.minusHours(1));
    }
}
