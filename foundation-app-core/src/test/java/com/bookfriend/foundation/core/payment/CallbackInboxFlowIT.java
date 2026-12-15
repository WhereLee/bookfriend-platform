package com.bookfriend.foundation.core.payment;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.core.RedisTestSupport;
import com.bookfriend.foundation.payment.callback.PaymentCallbackInboxHooks;
import com.bookfriend.foundation.payment.callback.PaymentCallbackInboxWorker;
import com.bookfriend.foundation.wallet.persistence.PayLedgerMapper;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest(properties = {
        "bookfriend.payment.callback.poll-ms=3600000",
        "bookfriend.payment.callback.nonce-cleanup-poll-ms=3600000",
        "bookfriend.payment.channel-sync.poll-ms=3600000",
        "bookfriend.payment.callback.max-attempts=3",
        "bookfriend.payment.callback.retry-base-ms=100",
        "bookfriend.payment.callback.retry-max-ms=400",
        "bookfriend.payment.callback.lease-seconds=1",
        "bookfriend.payment.callback.batch-size=50"
})
@AutoConfigureMockMvc
@Testcontainers
class CallbackInboxFlowIT {

    static final String CALLBACK_TARGET = PaymentChannelProtocol.CALLBACK_PATH;
    static final String RECEIVED_TOTAL = "payment_callback_inbox_received_total";
    static final String PROCESSED_TOTAL = "payment_callback_inbox_processed_total";
    static final String RETRY_TOTAL = "payment_callback_inbox_retry_total";
    static final String DEAD_TOTAL = "payment_callback_inbox_dead_total";
    static final String OLDEST_AGE_GAUGE = "payment_callback_inbox_oldest_age_seconds";
    static final String PENDING_GAUGE = "bookfriend_payment_callback_inbox_pending";
    static final String DEAD_GAUGE = "bookfriend_payment_callback_inbox_dead";
    static final int MAX_ATTEMPTS = 3;

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-callback-uploads-");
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
    private PaymentCallbackIntakeService intake;

    @Autowired
    private PaymentCallbackInboxWorker worker;

    @Autowired
    private PayLedgerMapper payLedger;

    @Autowired
    private MeterRegistry meters;

    @Value("${bookfriend.payment.mock-callback.secret}")
    private String callbackSecret;

    @MockitoBean
    private PaymentCallbackInboxHooks hooks;

    @BeforeEach
    void resetCallbackTables() {
        jdbc.update("DELETE FROM pay_callbacks");
        jdbc.update("DELETE FROM pay_callback_nonces");
    }

    @Test
    void rejectsInvalidSignatureTimestampAndMissingHeaders() throws Exception {
        Fixture fixture = fixture("sig", 1000);
        String body = callbackBody(fixture.paymentNo(), "MPTXN-" + UUID.randomUUID(), 1000,
                "SUCCESS", null);
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);

        mvc.perform(post(CALLBACK_TARGET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        String badNonce = newNonce();
        long timestamp = Instant.now().getEpochSecond();
        String badSignature = HmacSigner.sign("wrong-secret", "POST", CALLBACK_TARGET,
                String.valueOf(timestamp), badNonce, payload);
        mvc.perform(post(CALLBACK_TARGET)
                        .header(PaymentChannelProtocol.TS_HEADER, String.valueOf(timestamp))
                        .header(PaymentChannelProtocol.NONCE_HEADER, badNonce)
                        .header(PaymentChannelProtocol.SIG_HEADER, badSignature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        assertEquals(0L, nonceCount(badNonce));

        SignedCallback stale = signed(body, newNonce(),
                Instant.now().getEpochSecond() - 1000);
        postSigned(stale).andExpect(status().isUnauthorized());
        assertEquals(0L, nonceCount(stale.nonce()));

        SignedCallback future = signed(body, newNonce(),
                Instant.now().getEpochSecond() + 1000);
        postSigned(future).andExpect(status().isUnauthorized());
        assertEquals(0L, nonceCount(future.nonce()));

        SignedCallback wrongTarget = new SignedCallback(String.valueOf(timestamp), badNonce,
                HmacSigner.sign(callbackSecret, "POST", "/api/payments/mock/other",
                        String.valueOf(timestamp), badNonce, payload), payload);
        postSigned(wrongTarget).andExpect(status().isUnauthorized());
        assertEquals(0L, nonceCount(badNonce));

        SignedCallback valid = signed(body, badNonce, timestamp);
        postSigned(valid)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.status").value("RECEIVED"));
        assertEquals(1L, nonceCount(badNonce));
        assertEquals(1L, nonceCount(valid.nonce()));
    }

    @Test
    void rejectsNonceReplayEvenAfterBusinessProcessingFailure() throws Exception {
        Fixture fixture = fixture("replay", 1000);
        String external = "MPTXN-" + UUID.randomUUID();
        String body = callbackBody(fixture.paymentNo(), external, 1000, "SUCCESS", null);
        SignedCallback first = signed(body);
        postSigned(first)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(false));
        assertEquals(1L, nonceCount(first.nonce()));

        postSigned(first)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        long firstId = callbackId(fixture.paymentNo(), external);
        assertEquals(1, worker.pollOnce());
        assertEquals("PROCESSED", callbackStatus(firstId));
        assertEquals("SUCCEEDED", paymentStatus(fixture.paymentNo()));

        String orphanPaymentNo = "PAY-ORPHAN-" + UUID.randomUUID();
        String orphanExternal = "MPTXN-ORPHAN-" + UUID.randomUUID();
        String orphanBody = callbackBody(orphanPaymentNo, orphanExternal, 1000, "SUCCESS", null);
        SignedCallback orphan = signed(orphanBody);
        postSigned(orphan)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(false));
        long orphanId = callbackId(orphanPaymentNo, orphanExternal);

        assertEquals(0, worker.pollOnce());
        assertEquals("RETRY", callbackStatus(orphanId));
        assertEquals(1, attemptCount(orphanId));
        assertTrue(lastError(orphanId).contains("PaymentNotFoundException"));
        assertEquals(1L, nonceCount(orphan.nonce()));

        postSigned(orphan)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE id = ?", Long.class, orphanId));
    }

    @Test
    void rejectsInvalidPayloadsAfterConsumingNonce() throws Exception {
        Fixture fixture = fixture("payload", 1000);
        List<String> invalidPayloads = List.of(
                "not-json",
                "",
                callbackBody(fixture.paymentNo(), "", 1000, "SUCCESS", null),
                callbackBody(fixture.paymentNo(), "MPTXN-" + UUID.randomUUID(), 0, "SUCCESS", null),
                callbackBody(fixture.paymentNo(), "MPTXN-" + UUID.randomUUID(), 1000, "PAID", null),
                "{\"paymentNo\":\"" + fixture.paymentNo()
                        + "\",\"amountCents\":1000,\"status\":\"SUCCESS\"}");
        int consumed = 0;
        for (String body : invalidPayloads) {
            SignedCallback callback = signed(body);
            postSigned(callback)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
            assertEquals(1L, nonceCount(callback.nonce()));
            postSigned(callback)
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
            consumed++;
        }
        assertEquals(consumed, jdbc.queryForObject("SELECT COUNT(*) FROM pay_callback_nonces",
                Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM pay_callbacks", Long.class));
    }

    @Test
    void persistsInboxFieldsAndTreatsRepeatedDeliveryAsDuplicate() throws Exception {
        Fixture fixture = fixture("inbox", 1000);
        String external = "MPTXN-" + UUID.randomUUID();
        String body = callbackBody(fixture.paymentNo(), external, 1000, "SUCCESS", null);
        SignedCallback first = signed(body);

        postSigned(first)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.status").value("RECEIVED"));

        long id = callbackId(fixture.paymentNo(), external);
        Map<String, Object> row = callbackRow(id);
        assertEquals(fixture.paymentNo(), row.get("payment_no"));
        assertEquals(external, row.get("external_txn_id"));
        assertArrayEquals(first.body(), (byte[]) row.get("raw_payload"));
        assertEquals(first.signature(), row.get("signature"));
        assertEquals(Long.parseLong(first.timestamp()),
                ((Number) row.get("signature_timestamp")).longValue());
        assertEquals(first.nonce(), row.get("signature_nonce"));
        assertEquals(PaymentChannelProtocol.sha256Hex(first.body()), row.get("payload_sha256"));
        assertEquals(1000L, ((Number) row.get("amount_cents")).longValue());
        assertEquals("SUCCESS", row.get("callback_status"));
        assertNull(row.get("reason"));
        assertNotNull(row.get("received_at"));
        assertNotNull(row.get("next_attempt_at"));
        assertNotNull(row.get("updated_at"));
        assertNull(row.get("processed_at"));
        assertNull(row.get("last_error"));
        assertNull(row.get("locked_until"));
        assertNull(row.get("lease_owner"));
        assertEquals("RECEIVED", row.get("status"));
        assertEquals(0, ((Number) row.get("attempt_count")).intValue());
        assertTrue(booleanColumn("verified", id));
        assertFalse(booleanColumn("applied", id));
        assertEquals(1L, nonceCount(first.nonce()));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callback_nonces WHERE nonce = ? AND expires_at IS NOT NULL",
                Long.class, first.nonce()));

        SignedCallback duplicate = signed(body, newNonce(), Instant.now().getEpochSecond());
        postSigned(duplicate)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.status").value("RECEIVED"));

        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ? AND external_txn_id = ?",
                Long.class, fixture.paymentNo(), external));
        assertEquals(first.signature(), callbackRow(id).get("signature"));
        assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM pay_callback_nonces",
                Long.class));
    }

    @Test
    void workerProcessesSuccessCallbackOnceAndDuplicateRedeliveryDoesNotReapply()
            throws Exception {
        Fixture fixture = fixture("success", 1000);
        String external = "MPTXN-" + UUID.randomUUID();
        String body = callbackBody(fixture.paymentNo(), external, 1000, "SUCCESS", null);
        double receivedBefore = counter(RECEIVED_TOTAL);
        double processedBefore = counter(PROCESSED_TOTAL);
        SignedCallback callback = signed(body);

        PaymentCallbackIntakeService.CallbackAcceptResponse accepted = acceptDirect(callback);
        assertTrue(accepted.accepted());
        assertFalse(accepted.duplicate());
        assertEquals("RECEIVED", accepted.status());
        long id = accepted.callbackId();
        assertEquals(1.0, counter(RECEIVED_TOTAL) - receivedBefore, 0.0001);

        assertTrue(worker.pollOnce() >= 1);

        Map<String, Object> row = callbackRow(id);
        assertEquals("PROCESSED", row.get("status"));
        assertTrue(booleanColumn("applied", id));
        assertTrue(booleanColumn("verified", id));
        assertEquals(1, ((Number) row.get("attempt_count")).intValue());
        assertNotNull(row.get("processed_at"));
        assertNull(row.get("last_error"));
        assertNull(row.get("locked_until"));
        assertNull(row.get("lease_owner"));
        assertEquals("SUCCEEDED", paymentStatus(fixture.paymentNo()));
        assertEquals("PAID", orderStatus(fixture.orderId()));
        Map<String, Object> payment = jdbc.queryForMap(
                "SELECT status, external_txn_id, succeeded_at FROM pay_payments WHERE payment_no = ?",
                fixture.paymentNo());
        assertEquals("SUCCEEDED", payment.get("status"));
        assertEquals(external, payment.get("external_txn_id"));
        assertNotNull(payment.get("succeeded_at"));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM wlt_pay_txns WHERE idempotency_key = ?", Long.class,
                "pay:" + fixture.paymentNo()));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(1.0, counter(PROCESSED_TOTAL) - processedBefore, 0.0001);

        SignedCallback redelivery = signed(body, newNonce(), Instant.now().getEpochSecond());
        postSigned(redelivery)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.status").value("PROCESSED"));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ? AND external_txn_id = ?",
                Long.class, fixture.paymentNo(), external));
        assertEquals(0, worker.pollOnce());
        assertEquals(1.0, counter(RECEIVED_TOTAL) - receivedBefore, 0.0001);
        assertEquals(1.0, counter(PROCESSED_TOTAL) - processedBefore, 0.0001);
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM wlt_pay_txns WHERE idempotency_key = ?", Long.class,
                "pay:" + fixture.paymentNo()));
        assertEquals("PROCESSED", callbackStatus(id));
        assertEquals(1, attemptCount(id));
    }

    @Test
    void rejectsSameKeyWithDifferentPayloadAndExternalTxnOwnedByAnotherPayment()
            throws Exception {
        Fixture first = fixture("conflicta", 1000);
        Fixture second = fixture("conflictb", 1000);
        String external = "MPTXN-" + UUID.randomUUID();
        String body = callbackBody(first.paymentNo(), external, 1000, "SUCCESS", null);
        postSigned(signed(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(false));

        String changedPayload = callbackBody(first.paymentNo(), external, 999, "SUCCESS", null);
        postSigned(signed(changedPayload))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));

        String crossPayment = callbackBody(second.paymentNo(), external, 1000, "SUCCESS", null);
        postSigned(signed(crossPayment))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));

        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE external_txn_id = ?", Long.class,
                external));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?", Long.class,
                second.paymentNo()));
    }

    @Test
    void amountMismatchRetriesToDeadWithoutBlockingFollowingRecord() throws Exception {
        Fixture bad = fixture("amountbad", 1000);
        Fixture good = fixture("amountgood", 1000);
        String badExternal = "MPTXN-" + UUID.randomUUID();
        String badBody = callbackBody(bad.paymentNo(), badExternal, 999, "SUCCESS", null);
        String goodExternal = "MPTXN-" + UUID.randomUUID();
        String goodBody = callbackBody(good.paymentNo(), goodExternal, 1000, "SUCCESS", null);
        long badId = acceptDirect(signed(badBody)).callbackId();
        long goodId = acceptDirect(signed(goodBody)).callbackId();
        double deadBefore = counter(DEAD_TOTAL);
        double retryBefore = counter(RETRY_TOTAL);
        double processedBefore = counter(PROCESSED_TOTAL);

        awaitCallbackStatus(badId, "DEAD");
        assertEquals("PROCESSED", callbackStatus(goodId));

        Map<String, Object> badRow = callbackRow(badId);
        assertEquals("DEAD", badRow.get("status"));
        assertEquals(MAX_ATTEMPTS, ((Number) badRow.get("attempt_count")).intValue());
        assertEquals("PaymentConflictException: 回调金额不一致", badRow.get("last_error"));
        assertNull(badRow.get("next_attempt_at"));
        assertNull(badRow.get("locked_until"));
        assertNull(badRow.get("lease_owner"));
        assertNull(badRow.get("processed_at"));
        assertFalse(booleanColumn("applied", badId));
        assertEquals("INITIATED", paymentStatus(bad.paymentNo()));
        assertEquals("PENDING_PAYMENT", orderStatus(bad.orderId()));

        Map<String, Object> goodRow = callbackRow(goodId);
        assertEquals("PROCESSED", goodRow.get("status"));
        assertTrue(booleanColumn("applied", goodId));
        assertEquals("SUCCEEDED", paymentStatus(good.paymentNo()));
        assertEquals(goodExternal, jdbc.queryForObject(
                "SELECT external_txn_id FROM pay_payments WHERE payment_no = ?", String.class,
                good.paymentNo()));
        assertEquals("PAID", orderStatus(good.orderId()));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM wlt_pay_txns WHERE idempotency_key = ?", Long.class,
                "pay:" + good.paymentNo()));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM wlt_pay_txns WHERE idempotency_key = ?", Long.class,
                "pay:" + bad.paymentNo()));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(1.0, counter(DEAD_TOTAL) - deadBefore, 0.0001);
        assertEquals(2.0, counter(RETRY_TOTAL) - retryBefore, 0.0001);
        assertEquals(1.0, counter(PROCESSED_TOTAL) - processedBefore, 0.0001);

        postSigned(signed(badBody, newNonce(), Instant.now().getEpochSecond()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.duplicate").value(true))
                .andExpect(jsonPath("$.status").value("DEAD"));
        assertEquals(0, worker.pollOnce());
        assertEquals("DEAD", callbackStatus(badId));
        assertEquals(MAX_ATTEMPTS, attemptCount(badId));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE external_txn_id = ?", Long.class,
                badExternal));
    }

    @Test
    void claimHookCrashIsRecoveredAfterLeaseExpiry() throws Exception {
        Fixture fixture = fixture("lease", 1000);
        String external = "MPTXN-" + UUID.randomUUID();
        String body = callbackBody(fixture.paymentNo(), external, 1000, "SUCCESS", null);
        long id = acceptDirect(signed(body)).callbackId();
        doThrow(new IllegalStateException("crash after claim"))
                .doNothing()
                .when(hooks).afterClaim(eq(id), anyString());

        assertEquals(0, worker.pollOnce());
        Map<String, Object> stuck = callbackRow(id);
        assertEquals("PROCESSING", stuck.get("status"));
        assertEquals(1, ((Number) stuck.get("attempt_count")).intValue());
        assertNotNull(stuck.get("lease_owner"));
        assertNotNull(stuck.get("locked_until"));
        assertFalse(booleanColumn("applied", id));
        assertEquals("INITIATED", paymentStatus(fixture.paymentNo()));

        jdbc.update("UPDATE pay_callbacks SET locked_until = ? WHERE id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusSeconds(5), id);

        assertEquals(1, worker.pollOnce());
        Map<String, Object> recovered = callbackRow(id);
        assertEquals("PROCESSED", recovered.get("status"));
        assertEquals(2, ((Number) recovered.get("attempt_count")).intValue());
        assertTrue(booleanColumn("applied", id));
        assertNotNull(recovered.get("processed_at"));
        assertNull(recovered.get("last_error"));
        assertNull(recovered.get("locked_until"));
        assertNull(recovered.get("lease_owner"));
        assertEquals("SUCCEEDED", paymentStatus(fixture.paymentNo()));
        assertEquals("PAID", orderStatus(fixture.orderId()));
    }

    @Test
    void beforeApplyFailureRetriesWithBackoffThenSucceeds() throws Exception {
        Fixture fixture = fixture("backoff", 1000);
        String external = "MPTXN-" + UUID.randomUUID();
        String body = callbackBody(fixture.paymentNo(), external, 1000, "SUCCESS", null);
        long id = acceptDirect(signed(body)).callbackId();
        doThrow(new IllegalStateException("boom before commit"))
                .doNothing()
                .when(hooks).beforeApply(id);
        double retryBefore = counter(RETRY_TOTAL);
        double processedBefore = counter(PROCESSED_TOTAL);

        LocalDateTime beforePoll = LocalDateTime.now(ZoneOffset.UTC);
        assertEquals(0, worker.pollOnce());

        Map<String, Object> failed = callbackRow(id);
        assertEquals("RETRY", failed.get("status"));
        assertEquals(1, ((Number) failed.get("attempt_count")).intValue());
        assertEquals("IllegalStateException: boom before commit", failed.get("last_error"));
        assertNotNull(failed.get("next_attempt_at"));
        assertNull(failed.get("locked_until"));
        assertNull(failed.get("lease_owner"));
        assertFalse(booleanColumn("applied", id));
        assertEquals("INITIATED", paymentStatus(fixture.paymentNo()));
        assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM pay_callbacks
                WHERE id = ? AND next_attempt_at > ?
                  AND next_attempt_at < TIMESTAMPADD(MICROSECOND, 2000000, received_at)
                """, Long.class, id, beforePoll));
        assertEquals(1.0, counter(RETRY_TOTAL) - retryBefore, 0.0001);
        assertEquals(0.0, counter(PROCESSED_TOTAL) - processedBefore, 0.0001);

        Thread.sleep(250);
        assertEquals(1, worker.pollOnce());
        Map<String, Object> done = callbackRow(id);
        assertEquals("PROCESSED", done.get("status"));
        assertEquals(2, ((Number) done.get("attempt_count")).intValue());
        assertNull(done.get("last_error"));
        assertTrue(booleanColumn("applied", id));
        assertNotNull(done.get("processed_at"));
        assertEquals("SUCCEEDED", paymentStatus(fixture.paymentNo()));
        assertEquals("PAID", orderStatus(fixture.orderId()));
        assertEquals(1.0, counter(RETRY_TOTAL) - retryBefore, 0.0001);
        assertEquals(1.0, counter(PROCESSED_TOTAL) - processedBefore, 0.0001);
    }

    @Test
    void adminReplayResetsDeadCallbackWritesAuditAndEnforcesPermissions() throws Exception {
        Fixture fixture = fixture("replayadmin", 1000);
        String external = "MPTXN-" + UUID.randomUUID();
        String body = callbackBody(fixture.paymentNo(), external, 1000, "SUCCESS", null);
        SignedCallback callback = signed(body);
        long id = acceptDirect(callback).callbackId();
        doThrow(new IllegalStateException("boom before commit"))
                .doThrow(new IllegalStateException("boom before commit"))
                .doThrow(new IllegalStateException("boom before commit"))
                .when(hooks).beforeApply(id);
        awaitCallbackStatus(id, "DEAD");
        assertEquals(MAX_ATTEMPTS, attemptCount(id));

        String userToken = tokenFor(uniqueName("cb_user"), "USER");
        String supportToken = tokenFor(uniqueName("cb_support"), "SUPPORT");
        String adminName = uniqueName("cb_admin");
        String adminToken = tokenFor(adminName, "ADMIN");
        long adminId = jdbc.queryForObject("SELECT id FROM acct_users WHERE username = ?",
                Long.class, adminName);

        mvc.perform(get("/api/admin/payments/callbacks")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/payments/callbacks/" + id + "/replay")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"x\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/admin/payments/callbacks?status=DEAD&paymentNo=" + fixture.paymentNo())
                        .header("Authorization", "Bearer " + supportToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(id))
                .andExpect(jsonPath("$.items[0].paymentNo").value(fixture.paymentNo()))
                .andExpect(jsonPath("$.items[0].externalTxnId").value(external))
                .andExpect(jsonPath("$.items[0].status").value("DEAD"))
                .andExpect(jsonPath("$.items[0].verified").value(true))
                .andExpect(jsonPath("$.items[0].attemptCount").value(MAX_ATTEMPTS))
                .andExpect(jsonPath("$.items[0].lastError")
                        .value("IllegalStateException: boom before commit"))
                .andExpect(jsonPath("$.items[0].amountCents").value(1000))
                .andExpect(jsonPath("$.items[0].callbackStatus").value("SUCCESS"))
                .andExpect(jsonPath("$.items[0].payloadSha256")
                        .value(PaymentChannelProtocol.sha256Hex(callback.body())))
                .andExpect(jsonPath("$.items[0].signatureSummary")
                        .value(callback.signature().substring(0, 16) + "..."))
                .andExpect(jsonPath("$.items[0].rawPayload").doesNotExist())
                .andExpect(jsonPath("$.items[0].signature").doesNotExist());
        mvc.perform(post("/api/admin/payments/callbacks/" + id + "/replay")
                        .header("Authorization", "Bearer " + supportToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"x\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/admin/payments/callbacks/" + id)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.status").value("DEAD"))
                .andExpect(jsonPath("$.rawPayload").doesNotExist());
        mvc.perform(get("/api/admin/payments/callbacks/999999")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(post("/api/admin/payments/callbacks/999999/replay")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"x\"}"))
                .andExpect(status().isNotFound());

        String pendingBody = callbackBody(fixture.paymentNo(), "MPTXN-" + UUID.randomUUID(), 1000,
                "SUCCESS", null);
        long pendingId = acceptDirect(signed(pendingBody)).callbackId();
        mvc.perform(post("/api/admin/payments/callbacks/" + pendingId + "/replay")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"x\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        assertEquals("RECEIVED", callbackStatus(pendingId));
        jdbc.update("DELETE FROM pay_callbacks WHERE id = ?", pendingId);

        mvc.perform(post("/api/admin/payments/callbacks/" + id + "/replay")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"人工重放\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.status").value("RETRY"))
                .andExpect(jsonPath("$.attemptCount").value(0))
                .andExpect(jsonPath("$.lastError").doesNotExist())
                .andExpect(jsonPath("$.nextAttemptAt").isNotEmpty());

        Map<String, Object> replayed = callbackRow(id);
        assertEquals("RETRY", replayed.get("status"));
        assertEquals(0, ((Number) replayed.get("attempt_count")).intValue());
        assertNull(replayed.get("last_error"));
        assertNull(replayed.get("locked_until"));
        assertNull(replayed.get("lease_owner"));
        assertNotNull(replayed.get("next_attempt_at"));
        assertFalse(booleanColumn("applied", id));

        Map<String, Object> audit = jdbc.queryForMap("""
                SELECT actor_type, actor_id, action, target_type, target_id, detail_json
                FROM common_audit WHERE action = 'CALLBACK_REPLAY' AND target_id = ?
                """, id);
        assertEquals("ADMIN", audit.get("actor_type"));
        assertEquals(adminId, ((Number) audit.get("actor_id")).longValue());
        assertEquals("CALLBACK_REPLAY", audit.get("action"));
        assertEquals("payment_callback", audit.get("target_type"));
        assertEquals(id, ((Number) audit.get("target_id")).longValue());
        String detail = (String) audit.get("detail_json");
        assertTrue(detail.contains("\"callbackId\":" + id));
        assertTrue(detail.contains("\"oldStatus\":\"DEAD\""));
        assertTrue(detail.contains("人工重放"));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM common_audit WHERE action = 'CALLBACK_REPLAY' AND target_id = ?",
                Long.class, id));

        doNothing().when(hooks).beforeApply(id);
        assertEquals(1, worker.pollOnce());
        Map<String, Object> processed = callbackRow(id);
        assertEquals("PROCESSED", processed.get("status"));
        assertEquals(1, ((Number) processed.get("attempt_count")).intValue());
        assertTrue(booleanColumn("applied", id));
        assertNotNull(processed.get("processed_at"));
        assertEquals("SUCCEEDED", paymentStatus(fixture.paymentNo()));
        assertEquals("PAID", orderStatus(fixture.orderId()));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM wlt_pay_txns WHERE idempotency_key = ?", Long.class,
                "pay:" + fixture.paymentNo()));
    }

    @Test
    void legacyUnverifiedCallbacksAreNeverProcessedOrCountedByGauges() throws Exception {
        LocalDateTime hourAgo = LocalDateTime.now(ZoneOffset.UTC).minusHours(1);
        String deadPaymentNo = "PAY-LEGACY-DEAD-" + UUID.randomUUID();
        String receivedPaymentNo = "PAY-LEGACY-RECEIVED-" + UUID.randomUUID();
        String processingPaymentNo = "PAY-LEGACY-PROCESSING-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO pay_callbacks
                    (payment_no, external_txn_id, payload_sha256, signature, received_at, applied,
                     amount_cents, callback_status, reason, raw_payload, verified, status,
                     attempt_count, next_attempt_at, locked_until, lease_owner, last_error, updated_at)
                VALUES (?, ?, ?, NULL, ?, FALSE, 1000, 'SUCCESS', NULL, NULL, FALSE, 'DEAD', 0,
                        NULL, NULL, NULL, 'LEGACY_UNVERIFIED_CALLBACK', ?)
                """, deadPaymentNo, "MPTXN-" + UUID.randomUUID(), "a".repeat(64), hourAgo, hourAgo);
        jdbc.update("""
                INSERT INTO pay_callbacks
                    (payment_no, external_txn_id, payload_sha256, signature, received_at, applied,
                     amount_cents, callback_status, reason, raw_payload, verified, status,
                     attempt_count, next_attempt_at, updated_at)
                VALUES (?, ?, ?, NULL, ?, FALSE, 1000, 'SUCCESS', NULL, NULL, FALSE, 'RECEIVED', 0,
                        ?, ?)
                """, receivedPaymentNo, "MPTXN-" + UUID.randomUUID(), "b".repeat(64), hourAgo,
                hourAgo, hourAgo);
        jdbc.update("""
                INSERT INTO pay_callbacks
                    (payment_no, external_txn_id, payload_sha256, signature, received_at, applied,
                     amount_cents, callback_status, reason, raw_payload, verified, status,
                     attempt_count, locked_until, last_error, updated_at)
                VALUES (?, ?, ?, 'legacy-signature', ?, FALSE, 1000, 'SUCCESS', NULL, ?, FALSE,
                        'PROCESSING', 0, ?, 'LEGACY_PROCESSING', ?)
                """, processingPaymentNo, "MPTXN-" + UUID.randomUUID(), "c".repeat(64), hourAgo,
                "legacy-payload".getBytes(StandardCharsets.UTF_8), hourAgo, hourAgo);

        assertEquals(0, worker.pollOnce());
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE status = 'DEAD' AND verified = FALSE",
                Long.class));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE status = 'RECEIVED' AND verified = FALSE",
                Long.class));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE status = 'PROCESSING' AND verified = FALSE",
                Long.class));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE attempt_count > 0", Long.class));
        assertEquals(0.0, gauge(DEAD_GAUGE));
        assertEquals(0.0, gauge(PENDING_GAUGE));
        assertEquals(0.0, gauge(OLDEST_AGE_GAUGE));

        LocalDateTime pendingReceivedAt = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(120);
        byte[] pendingPayload = "{\"pending\":true}".getBytes(StandardCharsets.UTF_8);
        jdbc.update("""
                INSERT INTO pay_callbacks
                    (payment_no, external_txn_id, payload_sha256, signature, received_at, applied,
                     amount_cents, callback_status, reason, raw_payload, verified, status,
                     attempt_count, next_attempt_at, updated_at)
                VALUES (?, ?, ?, 'sig', ?, FALSE, 1000, 'SUCCESS', NULL, ?, TRUE, 'RECEIVED', 0,
                        ?, ?)
                """, "PAY-PENDING-" + UUID.randomUUID(), "MPTXN-" + UUID.randomUUID(),
                PaymentChannelProtocol.sha256Hex(pendingPayload), pendingReceivedAt, pendingPayload,
                LocalDateTime.now(ZoneOffset.UTC).plusHours(1), pendingReceivedAt);

        assertEquals(0, worker.pollOnce());
        assertEquals(1.0, gauge(PENDING_GAUGE));
        assertEquals(0.0, gauge(DEAD_GAUGE));
        double age = gauge(OLDEST_AGE_GAUGE);
        assertTrue(age >= 118.0 && age <= 300.0, "oldest age=" + age);
    }

    @Test
    void returnsServiceUnavailableWhenNonceOrInboxStorageIsUnavailable() throws Exception {
        Fixture fixture = fixture("storage", 1000);
        String external = "MPTXN-" + UUID.randomUUID();
        String body = callbackBody(fixture.paymentNo(), external, 1000, "SUCCESS", null);

        SignedCallback nonceFailure = signed(body);
        jdbc.execute("RENAME TABLE pay_callback_nonces TO pay_callback_nonces_bak");
        try {
            postSigned(nonceFailure)
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("UNAVAILABLE"));
        } finally {
            jdbc.execute("RENAME TABLE pay_callback_nonces_bak TO pay_callback_nonces");
        }
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM pay_callbacks", Long.class));
        assertEquals(0L, nonceCount(nonceFailure.nonce()));

        SignedCallback inboxFailure = signed(body, newNonce(), Instant.now().getEpochSecond());
        jdbc.execute("RENAME TABLE pay_callbacks TO pay_callbacks_bak");
        try {
            postSigned(inboxFailure)
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("UNAVAILABLE"));
        } finally {
            jdbc.execute("RENAME TABLE pay_callbacks_bak TO pay_callbacks");
        }
        assertEquals(1L, nonceCount(inboxFailure.nonce()));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM pay_callbacks", Long.class));

        postSigned(inboxFailure)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void failedCallbackMarksPaymentFailedWithoutPayingOrder() throws Exception {
        Fixture fixture = fixture("failed", 1000);
        String external = "MPFAIL-" + UUID.randomUUID();
        String body = callbackBody(fixture.paymentNo(), external, 1000, "FAILED", "CARD_DECLINED");
        long id = acceptDirect(signed(body)).callbackId();

        assertEquals(1, worker.pollOnce());

        assertEquals("PROCESSED", callbackStatus(id));
        assertEquals(1, attemptCount(id));
        assertTrue(booleanColumn("applied", id));
        Map<String, Object> payment = jdbc.queryForMap(
                "SELECT status, failed_reason, external_txn_id FROM pay_payments WHERE payment_no = ?",
                fixture.paymentNo());
        assertEquals("FAILED", payment.get("status"));
        assertEquals("CARD_DECLINED", payment.get("failed_reason"));
        assertNull(payment.get("external_txn_id"));
        assertEquals("PENDING_PAYMENT", orderStatus(fixture.orderId()));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM wlt_pay_txns WHERE idempotency_key = ?", Long.class,
                "pay:" + fixture.paymentNo()));
    }

    @Test
    void adminCallbackListSupportsFiltersAndPagination() throws Exception {
        Fixture fixture = fixture("adminlist", 1000);
        String adminToken = tokenFor(uniqueName("cb_admin"), "ADMIN");
        String externalOne = "MPTXN-" + UUID.randomUUID();
        String externalTwo = "MPTXN-" + UUID.randomUUID();
        String externalThree = "MPTXN-" + UUID.randomUUID();
        long idOne = acceptDirect(signed(callbackBody(fixture.paymentNo(), externalOne, 1000,
                "SUCCESS", null))).callbackId();
        acceptDirect(signed(callbackBody(fixture.paymentNo(), externalTwo, 1000, "SUCCESS", null)));
        acceptDirect(signed(callbackBody(fixture.paymentNo(), externalThree, 1000, "SUCCESS",
                null)));

        mvc.perform(get("/api/admin/payments/callbacks?paymentNo=" + fixture.paymentNo()
                        + "&size=2&page=0")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].externalTxnId").value(externalThree))
                .andExpect(jsonPath("$.items[1].externalTxnId").value(externalTwo))
                .andExpect(jsonPath("$.items[0].status").value("RECEIVED"))
                .andExpect(jsonPath("$.items[0].verified").value(true))
                .andExpect(jsonPath("$.items[0].applied").value(false))
                .andExpect(jsonPath("$.items[0].attemptCount").value(0))
                .andExpect(jsonPath("$.items[0].amountCents").value(1000))
                .andExpect(jsonPath("$.items[0].callbackStatus").value("SUCCESS"))
                .andExpect(jsonPath("$.items[0].signatureSummary").isNotEmpty())
                .andExpect(jsonPath("$.items[0].payloadSha256").isNotEmpty())
                .andExpect(jsonPath("$.items[0].rawPayload").doesNotExist());

        mvc.perform(get("/api/admin/payments/callbacks?paymentNo=" + fixture.paymentNo()
                        + "&size=2&page=1")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].externalTxnId").value(externalOne))
                .andExpect(jsonPath("$.hasNext").value(false));

        mvc.perform(get("/api/admin/payments/callbacks?paymentNo=" + fixture.paymentNo()
                        + "&status=RECEIVED")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(3));
        mvc.perform(get("/api/admin/payments/callbacks?paymentNo=" + fixture.paymentNo()
                        + "&status=DEAD")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0))
                .andExpect(jsonPath("$.items.length()").value(0));

        mvc.perform(get("/api/admin/payments/callbacks?status=BOGUS")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
        mvc.perform(get("/api/admin/payments/callbacks?size=0")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/payments/callbacks?page=-1")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/admin/payments/callbacks/" + idOne)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(idOne))
                .andExpect(jsonPath("$.paymentNo").value(fixture.paymentNo()))
                .andExpect(jsonPath("$.externalTxnId").value(externalOne))
                .andExpect(jsonPath("$.status").value("RECEIVED"))
                .andExpect(jsonPath("$.rawPayload").doesNotExist());
    }

    @Test
    void concurrentIdenticalCallbacksAllSucceedWithSingleInboxRow() throws Exception {
        Fixture fixture = fixture("concurrent", 1000);
        String external = "MPTXN-" + UUID.randomUUID();
        String body = callbackBody(fixture.paymentNo(), external, 1000, "SUCCESS", null);
        List<SignedCallback> callbacks = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            callbacks.add(signed(body, newNonce(), Instant.now().getEpochSecond()));
        }

        List<CallbackResult> results = runConcurrently(callbacks);

        assertEquals(4, results.size());
        assertTrue(results.stream().allMatch(result -> result.status() == 200),
                () -> "unexpected results: " + results);
        assertEquals(1L, results.stream().filter(result -> !result.duplicate()).count(),
                () -> "unexpected results: " + results);
        assertEquals(3L, results.stream().filter(CallbackResult::duplicate).count(),
                () -> "unexpected results: " + results);
        assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ? AND external_txn_id = ?
                """, Long.class, fixture.paymentNo(), external));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE external_txn_id = ?", Long.class,
                external));
        assertEquals(4L, jdbc.queryForObject("SELECT COUNT(*) FROM pay_callback_nonces",
                Long.class));
    }

    @Test
    void concurrentConflictingPayloadsYieldOneWinnerAndConflictsWithoutServerErrors()
            throws Exception {
        Fixture fixture = fixture("conflictrace", 1000);
        String external = "MPTXN-" + UUID.randomUUID();
        List<SignedCallback> callbacks = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            String body = callbackBody(fixture.paymentNo(), external, 1000, "SUCCESS",
                    "reason-" + index);
            callbacks.add(signed(body, newNonce(), Instant.now().getEpochSecond()));
        }

        List<CallbackResult> results = runConcurrently(callbacks);

        assertEquals(4, results.size());
        assertEquals(1L, results.stream().filter(result -> result.status() == 200).count(),
                () -> "unexpected results: " + results);
        assertEquals(3L, results.stream().filter(result -> result.status() == 409).count(),
                () -> "unexpected results: " + results);
        assertTrue(results.stream().noneMatch(result -> result.status() >= 500),
                () -> "unexpected results: " + results);
        CallbackResult winner = results.stream().filter(result -> result.status() == 200)
                .findFirst().orElseThrow();
        assertFalse(winner.duplicate());
        assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ? AND external_txn_id = ?
                """, Long.class, fixture.paymentNo(), external));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?", Long.class,
                fixture.paymentNo()));
    }

    private Fixture fixture(String label, long amountCents) throws Exception {
        String username = uniqueName("cb_" + label);
        String token = register(username);
        long userId = jdbc.queryForObject("SELECT id FROM acct_users WHERE username = ?",
                Long.class, username);
        String orderNo = "ORD-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO ord_orders
                    (order_no, user_id, product_id, product_snapshot_json, quantity, amount_cents,
                     status, idempotency_key, version, created_at, updated_at)
                VALUES (?, ?, 1, '{}', 1, ?, 'PENDING_PAYMENT', ?, 0, NOW(3), NOW(3))
                """, orderNo, userId, amountCents, "order-" + UUID.randomUUID());
        long orderId = jdbc.queryForObject("SELECT id FROM ord_orders WHERE order_no = ?",
                Long.class, orderNo);
        String paymentNo = "PAY-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO pay_payments
                    (payment_no, order_id, user_id, amount_cents, channel, status,
                     idempotency_key, request_hash, version, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'MOCK', 'INITIATED', ?, NULL, 0, NOW(3), NOW(3))
                """, paymentNo, orderId, userId, amountCents, "pay-" + UUID.randomUUID());
        assertNotNull(token);
        return new Fixture(userId, orderId, paymentNo, amountCents);
    }

    private String tokenFor(String username, String role) throws Exception {
        register(username);
        if (!"USER".equals(role)) {
            jdbc.update("UPDATE acct_users SET role = ? WHERE username = ?", role, username);
        }
        return login(username);
    }

    private String register(String username) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\","
                + "\"displayName\":\"" + username + "\"}";
        String response = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }

    private String login(String username) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\"}";
        String response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }

    private static String uniqueName(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private static String newNonce() {
        return "nonce-" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String callbackBody(String paymentNo, String externalTxnId, long amountCents,
                                       String status, String reason) {
        return "{\"eventId\":\"MPEVT-" + UUID.randomUUID() + "\",\"eventType\":\""
                + ("FAILED".equals(status) ? "PAYMENT_FAILED" : "PAYMENT_SUCCEEDED")
                + "\",\"paymentNo\":\"" + paymentNo + "\",\"externalTxnId\":\"" + externalTxnId
                + "\",\"amountCents\":" + amountCents + ",\"status\":\"" + status
                + "\",\"reason\":" + (reason == null ? "null" : "\"" + reason + "\"")
                + ",\"occurredAt\":\"2026-12-16T05:30:00.123Z\"}";
    }

    private SignedCallback signed(String body) {
        return signed(body, newNonce(), Instant.now().getEpochSecond());
    }

    private SignedCallback signed(String body, String nonce, long timestamp) {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        String signature = HmacSigner.sign(callbackSecret, "POST", CALLBACK_TARGET,
                String.valueOf(timestamp), nonce, payload);
        return new SignedCallback(String.valueOf(timestamp), nonce, signature, payload);
    }

    private ResultActions postSigned(SignedCallback callback) throws Exception {
        return mvc.perform(post(CALLBACK_TARGET)
                .header(PaymentChannelProtocol.TS_HEADER, callback.timestamp())
                .header(PaymentChannelProtocol.NONCE_HEADER, callback.nonce())
                .header(PaymentChannelProtocol.SIG_HEADER, callback.signature())
                .contentType(MediaType.APPLICATION_JSON)
                .content(callback.body()));
    }

    private List<CallbackResult> runConcurrently(List<SignedCallback> callbacks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(callbacks.size());
        CountDownLatch ready = new CountDownLatch(callbacks.size());
        CountDownLatch start = new CountDownLatch(1);
        List<CallbackResult> results = Collections.synchronizedList(new ArrayList<>());
        List<Exception> errors = Collections.synchronizedList(new ArrayList<>());
        try {
            for (SignedCallback callback : callbacks) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        MvcResult result = postSigned(callback).andReturn();
                        String responseBody = result.getResponse()
                                .getContentAsString(StandardCharsets.UTF_8);
                        int statusCode = result.getResponse().getStatus();
                        boolean duplicate = statusCode == 200
                                && Boolean.TRUE.equals(JsonPath.read(responseBody, "$.duplicate"));
                        results.add(new CallbackResult(statusCode, responseBody, duplicate));
                    } catch (Exception error) {
                        errors.add(error);
                    }
                });
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertTrue(errors.isEmpty(), () -> "unexpected errors: " + errors);
        return new ArrayList<>(results);
    }

    private PaymentCallbackIntakeService.CallbackAcceptResponse acceptDirect(SignedCallback callback) {
        return intake.accept(callback.timestamp(), callback.nonce(), callback.signature(),
                callback.body());
    }

    private Map<String, Object> callbackRow(long id) {
        return jdbc.queryForMap("SELECT * FROM pay_callbacks WHERE id = ?", id);
    }

    private long callbackId(String paymentNo, String externalTxnId) {
        return jdbc.queryForObject(
                "SELECT id FROM pay_callbacks WHERE payment_no = ? AND external_txn_id = ?",
                Long.class, paymentNo, externalTxnId);
    }

    private String callbackStatus(long id) {
        return jdbc.queryForObject("SELECT status FROM pay_callbacks WHERE id = ?", String.class,
                id);
    }

    private int attemptCount(long id) {
        return jdbc.queryForObject("SELECT attempt_count FROM pay_callbacks WHERE id = ?",
                Integer.class, id);
    }

    private String lastError(long id) {
        return jdbc.queryForObject("SELECT last_error FROM pay_callbacks WHERE id = ?",
                String.class, id);
    }

    private boolean booleanColumn(String column, long id) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_callbacks WHERE id = ? AND " + column + " = TRUE",
                Long.class, id) > 0;
    }

    private long nonceCount(String nonce) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM pay_callback_nonces WHERE nonce = ?",
                Long.class, nonce);
    }

    private String paymentStatus(String paymentNo) {
        return jdbc.queryForObject("SELECT status FROM pay_payments WHERE payment_no = ?",
                String.class, paymentNo);
    }

    private String orderStatus(long orderId) {
        return jdbc.queryForObject("SELECT status FROM ord_orders WHERE id = ?", String.class,
                orderId);
    }

    private void awaitCallbackStatus(long id, String expected) throws InterruptedException {
        for (int attempt = 0; attempt < 60; attempt++) {
            worker.pollOnce();
            if (expected.equals(callbackStatus(id))) {
                return;
            }
            Thread.sleep(60);
        }
        throw new AssertionError("callback " + id + " did not reach " + expected + " but was "
                + callbackStatus(id));
    }

    private double counter(String name) {
        return meters.get(name).counter().count();
    }

    private double gauge(String name) {
        return meters.get(name).gauge().value();
    }

    private record Fixture(long userId, long orderId, String paymentNo, long amountCents) {
    }

    private record SignedCallback(String timestamp, String nonce, String signature, byte[] body) {
    }

    private record CallbackResult(int status, String body, boolean duplicate) {
    }
}
