package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.persistence.UserMapper;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.core.internal.InternalHmacFilter;
import com.bookfriend.foundation.core.recon.ReconService;
import com.bookfriend.foundation.quota.service.QuotaService;
import com.bookfriend.foundation.wallet.service.WalletService;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class InternalContractIT {

    static final String SECRET = "internal-contract-secret-0123456789";
    static final Path UPLOAD_DIR;
    private static final String FINALIZE_ACTION = "QUOTA_ZERO_USAGE_FINALIZED";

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
        registry.add("bookfriend.internal.secret", () -> SECRET);
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private UserMapper users;

    @Autowired
    private AccountService accounts;

    @Autowired
    private WalletService wallet;

    @Autowired
    private QuotaService quota;

    @Autowired
    private ReconService recon;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private Clock clock;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void internalContracts() throws Exception {
        String alice = register("alice");
        long aliceId = users.findByUsername("alice").id();
        assertTrue(wallet.issueOrderCredits(aliceId, 7001, 1000, LocalDateTime.now(clock)));

        String reserveBody = "{\"user_id\":" + aliceId + ",\"session_id\":\"sess-1\","
                + "\"client_message_id\":\"m-1\",\"job_type\":\"chat\",\"estimate_credits\":500}";
        String ts = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        String reserved = mvc.perform(signedWith(HttpMethod.POST, "/internal/quota/reservations",
                        reserveBody, ts, nonce))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reserved_credits").value(500))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String reservationNo = JsonPath.read(reserved, "$.reservation_no");
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM common_internal_nonces WHERE nonce = ?", Long.class, nonce));
        assertTrue(jdbc.queryForObject(
                "SELECT expires_at > created_at FROM common_internal_nonces WHERE nonce = ?",
                Boolean.class, nonce));

        mvc.perform(signedWith(HttpMethod.POST, "/internal/quota/reservations", reserveBody, ts, nonce))
                .andExpect(status().isUnauthorized());
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM common_internal_nonces WHERE nonce = ?", Long.class, nonce));
        mvc.perform(signedWith(HttpMethod.POST, "/internal/quota/reservations", reserveBody,
                        Long.toString(Instant.now().getEpochSecond() - 1000), UUID.randomUUID().toString()))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/quota/reservations")
                        .contentType(MediaType.APPLICATION_JSON).content(reserveBody))
                .andExpect(status().isUnauthorized());

        String usageBody = "{\"user_id\":0,\"reservation_no\":\"" + reservationNo
                + "\",\"outcome\":\"success\",\"prompt_tokens\":2000,\"completion_tokens\":1000,"
                + "\"reasoning_tokens\":0,\"cached_tokens\":0,\"cache_miss_tokens\":0,"
                + "\"llm_calls\":1,\"tool_calls\":0,\"web_calls\":0,\"job_type\":\"chat\"}";
        mvc.perform(signed(HttpMethod.POST, "/internal/quota/usages", usageBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SETTLED"))
                .andExpect(jsonPath("$.actual_credits").value(4))
                .andExpect(jsonPath("$.charged").value(true));
        assertEquals(996, wallet.account(aliceId).availableCredits());
        Map<String, Object> legacyUsage = jdbc.queryForMap(
                "SELECT source, source_request_id FROM qt_usages WHERE reservation_no = ?",
                reservationNo);
        assertEquals("UNKNOWN", legacyUsage.get("source"));
        assertNull(legacyUsage.get("source_request_id"));

        String invalidUsage = usageBody.replace("\"prompt_tokens\":2000", "\"prompt_tokens\":-1");
        mvc.perform(signed(HttpMethod.POST, "/internal/quota/usages", invalidUsage))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        String second = "{\"user_id\":" + aliceId + ",\"session_id\":\"sess-1\","
                + "\"client_message_id\":\"m-2\",\"job_type\":\"chat\",\"estimate_credits\":100}";
        String secondReserved = mvc.perform(signed(HttpMethod.POST, "/internal/quota/reservations", second))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String secondNo = JsonPath.read(secondReserved, "$.reservation_no");
        mvc.perform(signed(HttpMethod.POST, "/internal/quota/reservations/" + secondNo + "/release", ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"));
        assertEquals(996, wallet.account(aliceId).availableCredits());

        long bookId = upload(alice);
        String ownerBody = "{\"session_id\":\"sess-9\",\"book_id\":" + bookId
                + ",\"user_id\":" + aliceId + "}";
        mvc.perform(signed(HttpMethod.POST, "/internal/session-owners", ownerBody))
                .andExpect(status().isOk());
        mvc.perform(signed(HttpMethod.GET, "/internal/session-owners/sess-9?probe=1", ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owned").value(true))
                .andExpect(jsonPath("$.user_id").value(aliceId))
                .andExpect(jsonPath("$.book_id").value(bookId));

        String ts2 = Long.toString(Instant.now().getEpochSecond());
        String nonce2 = UUID.randomUUID().toString();
        String badSig = HmacSigner.sign(SECRET, "GET", "/internal/session-owners/sess-9", ts2, nonce2,
                new byte[0]);
        mvc.perform(request(HttpMethod.GET, URI.create("/internal/session-owners/sess-9?probe=1"))
                        .header(InternalHmacFilter.TS_HEADER, ts2)
                        .header(InternalHmacFilter.NONCE_HEADER, nonce2)
                        .header(InternalHmacFilter.SIG_HEADER, badSig))
                .andExpect(status().isUnauthorized());

        mvc.perform(signed(HttpMethod.DELETE,
                        "/internal/session-owners/sess-9?user_id=" + aliceId, ""))
                .andExpect(status().isOk());
        mvc.perform(signed(HttpMethod.GET, "/internal/session-owners/sess-9", ""))
                .andExpect(jsonPath("$.owned").value(false));
    }

    @Test
    void renewContractExtendsReservedAndRejectsTerminalMissingAndCappedLeases() throws Exception {
        long userId = registerUser("renewcontract");
        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(userId, 71001, 1000, now));
        String path = "/internal/quota/reservations/";

        String activeNo = reserve(userId, "s-renew-1", "m-renew-1", 50);
        double renewedBefore = counterCount("quota_lease_renewed_total");
        double expiredBefore = counterCount("quota_expired_total");
        LocalDateTime beforeRenew = jdbc.queryForObject(
                "SELECT expires_at FROM qt_reservations WHERE reservation_no = ?",
                LocalDateTime.class, activeNo);
        mvc.perform(signed(HttpMethod.POST, path + activeNo + "/renew", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservation_no").value(activeNo))
                .andExpect(jsonPath("$.status").value("RESERVED"))
                .andExpect(jsonPath("$.expires_at").isNotEmpty());
        assertEquals(1, jdbc.queryForObject(
                "SELECT renew_count FROM qt_reservations WHERE reservation_no = ?",
                Integer.class, activeNo));
        assertTrue(jdbc.queryForObject(
                "SELECT expires_at FROM qt_reservations WHERE reservation_no = ?",
                LocalDateTime.class, activeNo).isAfter(beforeRenew));
        mvc.perform(signed(HttpMethod.POST, path + activeNo + "/renew", "{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESERVED"));
        assertEquals(2, jdbc.queryForObject(
                "SELECT renew_count FROM qt_reservations WHERE reservation_no = ?",
                Integer.class, activeNo));
        assertEquals(renewedBefore + 2, counterCount("quota_lease_renewed_total"));

        mvc.perform(signed(HttpMethod.POST, path + activeNo + "/release", ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"));
        mvc.perform(signed(HttpMethod.POST, path + activeNo + "/renew", "{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        assertEquals("RELEASED", quota.get(activeNo).status());

        String settledNo = reserve(userId, "s-renew-2", "m-renew-2", 50);
        mvc.perform(signed(HttpMethod.POST, "/internal/quota/usages",
                        usageBody(userId, settledNo, "SUCCESS", 100, 0, 0, 0, 0, "chat",
                                "PYTHON", "renew-usage-1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SETTLED"));
        mvc.perform(signed(HttpMethod.POST, path + settledNo + "/renew", "{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));

        mvc.perform(signed(HttpMethod.POST, path + "RSV-missing-renew" + "/renew", "{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        String cappedNo = reserve(userId, "s-renew-3", "m-renew-3", 50);
        jdbc.update("UPDATE qt_reservations SET renew_count = 8 WHERE reservation_no = ?",
                cappedNo);
        mvc.perform(signed(HttpMethod.POST, path + cappedNo + "/renew", "{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        assertEquals("RESERVED", quota.get(cappedNo).status());
        mvc.perform(signed(HttpMethod.POST, path + cappedNo + "/release", ""))
                .andExpect(status().isOk());

        String maxLeaseNo = reserve(userId, "s-renew-4", "m-renew-4", 50);
        jdbc.update("UPDATE qt_reservations SET max_lease_at = ? WHERE reservation_no = ?",
                now.minusMinutes(1), maxLeaseNo);
        mvc.perform(signed(HttpMethod.POST, path + maxLeaseNo + "/renew", "{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        mvc.perform(signed(HttpMethod.POST, path + maxLeaseNo + "/release", ""))
                .andExpect(status().isOk());

        String expiredNo = reserve(userId, "s-renew-5", "m-renew-5", 50);
        jdbc.update("UPDATE qt_reservations SET expires_at = ? WHERE reservation_no = ?",
                now.minusMinutes(1), expiredNo);
        assertEquals(1, quota.expireExpired(now));
        assertEquals("EXPIRED", quota.get(expiredNo).status());
        mvc.perform(signed(HttpMethod.POST, path + expiredNo + "/renew", "{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        assertEquals("EXPIRED", quota.get(expiredNo).status());
        assertEquals(999, wallet.account(userId).availableCredits());
        assertEquals(0, wallet.account(userId).frozenCredits());
        assertEquals(renewedBefore + 2, counterCount("quota_lease_renewed_total"));
        assertEquals(expiredBefore + 1, counterCount("quota_expired_total"));
    }

    @Test
    void finalizeUnusedReleasesReservedAndIsIdempotent() throws Exception {
        long userId = registerUser("finalizeuser");
        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(userId, 72001, 1000, now));
        String reservationNo = reserve(userId, "s-fin-1", "m-fin-1", 500);
        assertEquals(500, wallet.account(userId).availableCredits());
        assertEquals(500, wallet.account(userId).frozenCredits());
        assertTrue(quota.hasOpenReservations(userId));

        double finalizedBefore = counterCount("quota_zero_usage_finalized_total");
        double releasedBefore = counterCount("quota_released_total");
        String body = finalizeBody("python", "turn-fin-1:finalize", "cancelled_without_usage");
        String path = "/internal/quota/reservations/" + reservationNo + "/finalize-unused";
        mvc.perform(signed(HttpMethod.POST, path, body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservation_no").value(reservationNo))
                .andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.outcome").value("CANCELLED"))
                .andExpect(jsonPath("$.actual_credits").value(0))
                .andExpect(jsonPath("$.unbilled_credits").value(0))
                .andExpect(jsonPath("$.charged").value(false))
                .andExpect(jsonPath("$.idempotent").value(false));

        assertEquals(1000, wallet.account(userId).availableCredits());
        assertEquals(0, wallet.account(userId).frozenCredits());
        assertFalse(quota.hasOpenReservations(userId));
        assertFalse(quota.hasOutstandingUnbilled(userId));

        Map<String, Object> reservation = jdbc.queryForMap("""
                SELECT status, actual_credits, unbilled_credits, settled_at
                FROM qt_reservations WHERE reservation_no = ?
                """, reservationNo);
        assertEquals("RELEASED", reservation.get("status"));
        assertEquals(0L, ((Number) reservation.get("actual_credits")).longValue());
        assertEquals(0L, ((Number) reservation.get("unbilled_credits")).longValue());
        assertNotNull(reservation.get("settled_at"));

        Map<String, Object> usage = jdbc.queryForMap("""
                SELECT outcome, prompt_tokens, completion_tokens, reasoning_tokens, cached_tokens,
                       cache_miss_tokens, llm_calls, tool_calls, web_calls, job_type,
                       actual_credits, unbilled_credits, written_off_credits, idempotency_key,
                       request_hash, source, source_request_id
                FROM qt_usages WHERE reservation_no = ?
                """, reservationNo);
        assertEquals("CANCELLED", usage.get("outcome"));
        assertEquals(0L, ((Number) usage.get("prompt_tokens")).longValue());
        assertEquals(0L, ((Number) usage.get("completion_tokens")).longValue());
        assertEquals(0L, ((Number) usage.get("reasoning_tokens")).longValue());
        assertEquals(0L, ((Number) usage.get("cached_tokens")).longValue());
        assertEquals(0L, ((Number) usage.get("cache_miss_tokens")).longValue());
        assertEquals(0, ((Number) usage.get("llm_calls")).intValue());
        assertEquals(0, ((Number) usage.get("tool_calls")).intValue());
        assertEquals(0, ((Number) usage.get("web_calls")).intValue());
        assertEquals(0L, ((Number) usage.get("actual_credits")).longValue());
        assertEquals(0L, ((Number) usage.get("unbilled_credits")).longValue());
        assertEquals(0L, ((Number) usage.get("written_off_credits")).longValue());
        assertEquals("chat", usage.get("job_type"));
        assertEquals("usage:" + reservationNo, usage.get("idempotency_key"));
        assertEquals("PYTHON", usage.get("source"));
        assertEquals("turn-fin-1:finalize", usage.get("source_request_id"));

        Map<String, Object> audit = latestFinalizeAudit(userId);
        assertEquals("PYTHON", audit.get("actor_type"));
        assertEquals("user", audit.get("target_type"));
        String detail = (String) audit.get("detail_json");
        assertTrue(detail.contains("\"reservationNo\":\"" + reservationNo + "\""), detail);
        assertTrue(detail.contains("\"source\":\"PYTHON\""), detail);
        assertTrue(detail.contains("\"sourceRequestId\":\"turn-fin-1:finalize\""), detail);
        assertTrue(detail.contains("\"reason\":\"cancelled_without_usage\""), detail);
        assertTrue(detail.contains("\"status\":\"RELEASED\""), detail);

        assertEquals(1L, usageCount(reservationNo));
        assertEquals(1L, finalizeAuditCount(userId));
        assertEquals(finalizedBefore + 1, counterCount("quota_zero_usage_finalized_total"));
        assertEquals(releasedBefore + 1, counterCount("quota_released_total"));
        assertReconOk("expiredUnreportedReservations", "usageDetailConsistency",
                "usagePriceConsistency", "reservationUsagePricingConsistency",
                "duplicateReservationUsage", "settledReservationUsage");
        assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM wlt_token_txns
                WHERE user_id = ? AND type = 'RELEASE' AND idempotency_key = ?
                """, Long.class, userId, "release:" + reservationNo));

        mvc.perform(signed(HttpMethod.POST, path, body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservation_no").value(reservationNo))
                .andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.outcome").value("CANCELLED"))
                .andExpect(jsonPath("$.actual_credits").value(0))
                .andExpect(jsonPath("$.unbilled_credits").value(0))
                .andExpect(jsonPath("$.charged").value(false))
                .andExpect(jsonPath("$.idempotent").value(true));

        mvc.perform(signed(HttpMethod.POST, path,
                        finalizeBody("ADMIN", "turn-fin-1:finalize-retry")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotent").value(true))
                .andExpect(jsonPath("$.status").value("RELEASED"));
        assertEquals(1L, usageCount(reservationNo));
        assertEquals(1L, finalizeAuditCount(userId));
        assertEquals(finalizedBefore + 1, counterCount("quota_zero_usage_finalized_total"));
        assertEquals(releasedBefore + 1, counterCount("quota_released_total"));
        assertEquals(1000, wallet.account(userId).availableCredits());
        assertEquals(0, wallet.account(userId).frozenCredits());
        assertFalse(quota.hasOpenReservations(userId));
        assertEquals("PYTHON", jdbc.queryForObject(
                "SELECT source FROM qt_usages WHERE reservation_no = ?", String.class,
                reservationNo));
    }

    @Test
    void finalizeUnusedHandlesReleasedAndExpiredReservationsWithoutDoubleRelease()
            throws Exception {
        long userId = registerUser("finalizeterminal");
        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(userId, 73001, 1000, now));

        String releasedNo = reserve(userId, "s-fin-rel", "m-fin-rel", 100);
        assertEquals(900, wallet.account(userId).availableCredits());
        assertEquals(100, wallet.account(userId).frozenCredits());
        mvc.perform(signed(HttpMethod.POST,
                        "/internal/quota/reservations/" + releasedNo + "/release", ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"));
        assertEquals(1000, wallet.account(userId).availableCredits());
        assertTrue(quota.hasOpenReservations(userId));
        double finalizedBefore = counterCount("quota_zero_usage_finalized_total");
        double releasedBefore = counterCount("quota_released_total");

        mvc.perform(signed(HttpMethod.POST,
                        "/internal/quota/reservations/" + releasedNo + "/finalize-unused",
                        finalizeBody("admin", "rel-1:finalize")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.outcome").value("CANCELLED"))
                .andExpect(jsonPath("$.actual_credits").value(0))
                .andExpect(jsonPath("$.unbilled_credits").value(0))
                .andExpect(jsonPath("$.charged").value(false))
                .andExpect(jsonPath("$.idempotent").value(false));
        assertFalse(quota.hasOpenReservations(userId));
        assertEquals(1000, wallet.account(userId).availableCredits());
        assertEquals(0, wallet.account(userId).frozenCredits());
        assertEquals("ADMIN", jdbc.queryForObject(
                "SELECT source FROM qt_usages WHERE reservation_no = ?", String.class,
                releasedNo));
        assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM wlt_token_txns WHERE user_id = ? AND type = 'RELEASE'
                """, Long.class, userId));
        assertEquals(finalizedBefore + 1, counterCount("quota_zero_usage_finalized_total"));
        assertEquals(releasedBefore, counterCount("quota_released_total"));

        mvc.perform(signed(HttpMethod.POST,
                        "/internal/quota/reservations/" + releasedNo + "/finalize-unused",
                        finalizeBody("ADMIN", "rel-1:finalize")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.idempotent").value(true));
        assertEquals(1L, usageCount(releasedNo));
        assertEquals(finalizedBefore + 1, counterCount("quota_zero_usage_finalized_total"));

        String expiredNo = reserve(userId, "s-fin-exp", "m-fin-exp", 200);
        assertEquals(800, wallet.account(userId).availableCredits());
        assertEquals(200, wallet.account(userId).frozenCredits());
        double expiredBefore = counterCount("quota_expired_total");
        jdbc.update("UPDATE qt_reservations SET expires_at = ? WHERE reservation_no = ?",
                now.minusMinutes(1), expiredNo);
        assertEquals(1, quota.expireExpired(now));
        assertEquals("EXPIRED", quota.get(expiredNo).status());
        assertEquals(expiredBefore + 1, counterCount("quota_expired_total"));
        assertEquals(1000, wallet.account(userId).availableCredits());
        assertEquals(0, wallet.account(userId).frozenCredits());
        assertTrue(quota.hasOpenReservations(userId));
        assertEquals(2L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM wlt_token_txns WHERE user_id = ? AND type = 'RELEASE'
                """, Long.class, userId));

        mvc.perform(signed(HttpMethod.POST,
                        "/internal/quota/reservations/" + expiredNo + "/finalize-unused",
                        finalizeBody("SYSTEM", "exp-1:finalize")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.outcome").value("CANCELLED"))
                .andExpect(jsonPath("$.actual_credits").value(0))
                .andExpect(jsonPath("$.unbilled_credits").value(0))
                .andExpect(jsonPath("$.charged").value(false))
                .andExpect(jsonPath("$.idempotent").value(false));
        assertFalse(quota.hasOpenReservations(userId));
        assertEquals(1000, wallet.account(userId).availableCredits());
        assertEquals(0, wallet.account(userId).frozenCredits());
        assertEquals(2L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM wlt_token_txns WHERE user_id = ? AND type = 'RELEASE'
                """, Long.class, userId));
        Map<String, Object> expiredUsage = jdbc.queryForMap("""
                SELECT outcome, actual_credits, unbilled_credits, source, source_request_id
                FROM qt_usages WHERE reservation_no = ?
                """, expiredNo);
        assertEquals("CANCELLED", expiredUsage.get("outcome"));
        assertEquals(0L, ((Number) expiredUsage.get("actual_credits")).longValue());
        assertEquals(0L, ((Number) expiredUsage.get("unbilled_credits")).longValue());
        assertEquals("SYSTEM", expiredUsage.get("source"));
        assertEquals("exp-1:finalize", expiredUsage.get("source_request_id"));
        assertEquals(2L, finalizeAuditCount(userId));
        assertEquals(finalizedBefore + 2, counterCount("quota_zero_usage_finalized_total"));
        assertEquals(releasedBefore, counterCount("quota_released_total"));
        assertEquals(expiredBefore + 1, counterCount("quota_expired_total"));
        assertReconOk("expiredUnreportedReservations", "usageDetailConsistency",
                "reservationUsagePricingConsistency", "duplicateReservationUsage");

        mvc.perform(signed(HttpMethod.POST,
                        "/internal/quota/reservations/" + expiredNo + "/finalize-unused",
                        finalizeBody("SYSTEM", "exp-1:finalize")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.idempotent").value(true));
        assertEquals(1L, usageCount(expiredNo));
        assertEquals(2L, finalizeAuditCount(userId));
    }

    @Test
    void finalizeUnusedConflictsWithReportedUsageAndValidatesRequests() throws Exception {
        long userId = registerUser("finalizeconflict");
        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(userId, 74001, 1000, now));

        String settledNo = reserve(userId, "s-fin-c1", "m-fin-c1", 100);
        mvc.perform(signed(HttpMethod.POST, "/internal/quota/usages",
                        usageBody(userId, settledNo, "SUCCESS", 2000, 1000, 0, 0, 0, "chat",
                                " python ", "turn-c1:usage")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SETTLED"))
                .andExpect(jsonPath("$.actual_credits").value(4))
                .andExpect(jsonPath("$.charged").value(true));
        assertEquals(996, wallet.account(userId).availableCredits());
        Map<String, Object> attributedUsage = jdbc.queryForMap("""
                SELECT source, source_request_id FROM qt_usages WHERE reservation_no = ?
                """, settledNo);
        assertEquals("PYTHON", attributedUsage.get("source"));
        assertEquals("turn-c1:usage", attributedUsage.get("source_request_id"));
        assertEquals(0L, finalizeAuditCount(userId));

        String validBody = finalizeBody("PYTHON", "turn-c1:finalize");
        mvc.perform(signed(HttpMethod.POST,
                        "/internal/quota/reservations/" + settledNo + "/finalize-unused",
                        validBody))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        assertEquals(1L, usageCount(settledNo));
        assertEquals(0L, finalizeAuditCount(userId));
        assertEquals(996, wallet.account(userId).availableCredits());

        String pendingNo = reserve(userId, "s-fin-c2", "m-fin-c2", 50);
        assertEquals(946, wallet.account(userId).availableCredits());
        assertEquals(50, wallet.account(userId).frozenCredits());
        String pendingPath = "/internal/quota/reservations/" + pendingNo + "/finalize-unused";
        String[] invalidBodies = {
                "{\"source\":\"ROBOT\",\"source_request_id\":\"req-1\"}",
                "{\"source_request_id\":\"req-1\"}",
                "{\"source\":\"PYTHON\"}",
                "{\"source\":\"PYTHON\",\"source_request_id\":\"\"}",
                "{\"source\":\"PYTHON\",\"source_request_id\":\"" + "a".repeat(129) + "\"}",
                "{\"source\":\"PYTHON\",\"source_request_id\":\"req-1\",\"reason\":\""
                        + "r".repeat(257) + "\"}",
                "{}"
        };
        for (String invalid : invalidBodies) {
            mvc.perform(signed(HttpMethod.POST, pendingPath, invalid))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        mvc.perform(post(pendingPath)
                        .contentType(MediaType.APPLICATION_JSON).content(validBody))
                .andExpect(status().isUnauthorized());
        String badTs = Long.toString(Instant.now().getEpochSecond());
        String badNonce = UUID.randomUUID().toString();
        String badSignature = HmacSigner.sign(SECRET, "POST", pendingPath, badTs, badNonce,
                new byte[0]);
        mvc.perform(request(HttpMethod.POST, URI.create(pendingPath))
                        .header(InternalHmacFilter.TS_HEADER, badTs)
                        .header(InternalHmacFilter.NONCE_HEADER, badNonce)
                        .header(InternalHmacFilter.SIG_HEADER, badSignature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isUnauthorized());
        assertEquals("RESERVED", quota.get(pendingNo).status());
        assertEquals(0L, usageCount(pendingNo));
        assertEquals(0L, finalizeAuditCount(userId));
        assertEquals(50, wallet.account(userId).frozenCredits());

        mvc.perform(signed(HttpMethod.POST,
                        "/internal/quota/reservations/RSV-missing-finalize/finalize-unused",
                        validBody))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        mvc.perform(signed(HttpMethod.POST, "/internal/quota/usages",
                        usageBody(userId, pendingNo, "SUCCESS", 1000, 0, 0, 0, 0, "chat",
                                "ROBOT", "bad-source-1")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(signed(HttpMethod.POST, "/internal/quota/usages",
                        usageBody(userId, pendingNo, "SUCCESS", 1000, 0, 0, 0, 0, "chat",
                                "PYTHON", "")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(signed(HttpMethod.POST, "/internal/quota/usages",
                        usageBody(userId, pendingNo, "SUCCESS", 1000, 0, 0, 0, 0, "chat",
                                "PYTHON", "b".repeat(129))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        assertEquals("RESERVED", quota.get(pendingNo).status());
        assertEquals(0L, usageCount(pendingNo));

        mvc.perform(signed(HttpMethod.POST,
                        "/internal/quota/reservations/" + pendingNo + "/release", ""))
                .andExpect(status().isOk());
        assertEquals(996, wallet.account(userId).availableCredits());
    }

    @Test
    void finalizeUnusedAfterZeroUsageSettlementIsIdempotent() throws Exception {
        long userId = registerUser("finalizezero");
        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(userId, 75001, 1000, now));

        String cancelledNo = reserve(userId, "s-fin-z1", "m-fin-z1", 100);
        mvc.perform(signed(HttpMethod.POST, "/internal/quota/usages",
                        zeroUsageBody(userId, cancelledNo, "CANCELLED", "ADMIN",
                                "zero-1:usage")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SETTLED"))
                .andExpect(jsonPath("$.actual_credits").value(0))
                .andExpect(jsonPath("$.unbilled_credits").value(0));
        assertEquals("SETTLED", quota.get(cancelledNo).status());
        assertEquals(1000, wallet.account(userId).availableCredits());
        assertEquals(0, wallet.account(userId).frozenCredits());
        assertFalse(quota.hasOpenReservations(userId));
        double finalizedBefore = counterCount("quota_zero_usage_finalized_total");

        mvc.perform(signed(HttpMethod.POST,
                        "/internal/quota/reservations/" + cancelledNo + "/finalize-unused",
                        finalizeBody("PYTHON", "zero-1:finalize")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reservation_no").value(cancelledNo))
                .andExpect(jsonPath("$.status").value("SETTLED"))
                .andExpect(jsonPath("$.outcome").value("CANCELLED"))
                .andExpect(jsonPath("$.actual_credits").value(0))
                .andExpect(jsonPath("$.unbilled_credits").value(0))
                .andExpect(jsonPath("$.charged").value(false))
                .andExpect(jsonPath("$.idempotent").value(true));
        assertEquals(1L, usageCount(cancelledNo));
        assertEquals("ADMIN", jdbc.queryForObject(
                "SELECT source FROM qt_usages WHERE reservation_no = ?", String.class,
                cancelledNo));
        assertEquals(0L, finalizeAuditCount(userId));
        assertEquals(finalizedBefore, counterCount("quota_zero_usage_finalized_total"));
        assertEquals(1000, wallet.account(userId).availableCredits());

        String successZeroNo = reserve(userId, "s-fin-z2", "m-fin-z2", 100);
        mvc.perform(signed(HttpMethod.POST, "/internal/quota/usages",
                        zeroUsageBody(userId, successZeroNo, "SUCCESS", "PYTHON",
                                "zero-2:usage")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SETTLED"));
        mvc.perform(signed(HttpMethod.POST,
                        "/internal/quota/reservations/" + successZeroNo + "/finalize-unused",
                        finalizeBody("PYTHON", "zero-2:finalize")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
        assertEquals(1L, usageCount(successZeroNo));
        assertEquals(1000, wallet.account(userId).availableCredits());
        assertReconOk("usageDetailConsistency", "usagePriceConsistency",
                "reservationUsagePricingConsistency", "duplicateReservationUsage");
    }

    @Test
    void finalizeUnusedCopiesReservationPricingSnapshot() throws Exception {
        long userId = registerUser("finalizepriced");
        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(userId, 76001, 1000, now));
        jdbc.update("""
                INSERT INTO qt_pricing_rules
                    (provider, model, input_credits_per_k, output_credits_per_k,
                     reasoning_credits_per_k, cached_credits_per_k, effective_from, active,
                     created_at)
                VALUES ('finp', 'm1', 10, 20, 30, 40, '2026-01-01 00:00:00', TRUE, ?)
                """, now);
        String reserveBody = "{\"user_id\":" + userId + ",\"session_id\":\"s-fin-p\","
                + "\"client_message_id\":\"m-fin-p\",\"job_type\":\"chat\",\"estimate_credits\":0,"
                + "\"provider\":\"finp\",\"model\":\"m1\",\"prompt_tokens\":1000,"
                + "\"max_output_tokens\":0}";
        String reserved = mvc.perform(signed(HttpMethod.POST, "/internal/quota/reservations",
                        reserveBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reserved_credits").value(10))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String reservationNo = JsonPath.read(reserved, "$.reservation_no");
        Map<String, Object> reservation = jdbc.queryForMap("""
                SELECT pricing_rule_id, input_credits_per_k, output_credits_per_k,
                       reasoning_credits_per_k, cached_credits_per_k
                FROM qt_reservations WHERE reservation_no = ?
                """, reservationNo);
        assertNotNull(reservation.get("pricing_rule_id"));

        mvc.perform(signed(HttpMethod.POST,
                        "/internal/quota/reservations/" + reservationNo + "/finalize-unused",
                        finalizeBody("PYTHON", "priced-1:finalize")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RELEASED"))
                .andExpect(jsonPath("$.idempotent").value(false));
        Map<String, Object> usage = jdbc.queryForMap("""
                SELECT pricing_rule_id, input_credits_per_k, output_credits_per_k,
                       reasoning_credits_per_k, cached_credits_per_k, actual_credits,
                       unbilled_credits, written_off_credits
                FROM qt_usages WHERE reservation_no = ?
                """, reservationNo);
        for (String column : List.of("pricing_rule_id", "input_credits_per_k",
                "output_credits_per_k", "reasoning_credits_per_k", "cached_credits_per_k")) {
            assertEquals(((Number) reservation.get(column)).longValue(),
                    ((Number) usage.get(column)).longValue(), column);
        }
        assertEquals(0L, ((Number) usage.get("actual_credits")).longValue());
        assertEquals(0L, ((Number) usage.get("unbilled_credits")).longValue());
        assertEquals(0L, ((Number) usage.get("written_off_credits")).longValue());
        assertEquals(1000, wallet.account(userId).availableCredits());
        assertFalse(quota.hasOpenReservations(userId));
        assertReconOk("usagePriceConsistency", "reservationUsagePricingConsistency",
                "usageDetailConsistency", "duplicateReservationUsage");
    }

    @Test
    void concurrentFinalizeUnusedCallsFinalizeOnce() throws Exception {
        long userId = registerUser("finalizeconc");
        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(userId, 77001, 1000, now));
        String reservationNo = reserve(userId, "s-fin-conc", "m-fin-conc", 300);
        String path = "/internal/quota/reservations/" + reservationNo + "/finalize-unused";
        String body = finalizeBody("PYTHON", "conc-1:finalize");
        double finalizedBefore = counterCount("quota_zero_usage_finalized_total");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        List<String> responses = new ArrayList<>();
        try {
            for (int index = 0; index < 2; index++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return mvc.perform(signed(HttpMethod.POST, path, body))
                            .andExpect(status().isOk())
                            .andReturn().getResponse()
                            .getContentAsString(StandardCharsets.UTF_8);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            for (Future<String> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        long fresh = 0;
        long idempotent = 0;
        for (String response : responses) {
            assertEquals("RELEASED", JsonPath.read(response, "$.status"), response);
            if (Boolean.TRUE.equals(JsonPath.read(response, "$.idempotent"))) {
                idempotent++;
            } else {
                fresh++;
            }
        }
        assertEquals(1, fresh, responses.toString());
        assertEquals(1, idempotent, responses.toString());
        assertEquals(1L, usageCount(reservationNo));
        assertEquals(1L, finalizeAuditCount(userId));
        assertEquals(finalizedBefore + 1, counterCount("quota_zero_usage_finalized_total"));
        assertEquals(1000, wallet.account(userId).availableCredits());
        assertEquals(0, wallet.account(userId).frozenCredits());
        assertFalse(quota.hasOpenReservations(userId));
        assertReconOk("usageDetailConsistency", "duplicateReservationUsage",
                "settledReservationUsage");
    }

    private MockHttpServletRequestBuilder signed(HttpMethod method, String pathAndQuery, String body) {
        return signedWith(method, pathAndQuery, body,
                Long.toString(Instant.now().getEpochSecond()), UUID.randomUUID().toString());
    }

    private MockHttpServletRequestBuilder signedWith(HttpMethod method, String pathAndQuery,
                                                     String body, String timestamp, String nonce) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String signature = HmacSigner.sign(SECRET, method.name(), pathAndQuery, timestamp, nonce, bytes);
        return request(method, URI.create(pathAndQuery))
                .header(InternalHmacFilter.TS_HEADER, timestamp)
                .header(InternalHmacFilter.NONCE_HEADER, nonce)
                .header(InternalHmacFilter.SIG_HEADER, signature)
                .contentType(MediaType.APPLICATION_JSON)
                .content(bytes);
    }

    private long registerUser(String username) {
        User user = accounts.register(username, "Password123", username);
        return user.id();
    }

    private String reserve(long userId, String sessionId, String messageId, long estimateCredits)
            throws Exception {
        String body = "{\"user_id\":" + userId + ",\"session_id\":\"" + sessionId
                + "\",\"client_message_id\":\"" + messageId + "\",\"job_type\":\"chat\","
                + "\"estimate_credits\":" + estimateCredits + "}";
        String response = mvc.perform(signed(HttpMethod.POST, "/internal/quota/reservations", body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.reservation_no");
    }

    private static String usageBody(long userId, String reservationNo, String outcome,
                                    long promptTokens, long completionTokens, long reasoningTokens,
                                    long cachedTokens, long cacheMissTokens, String jobType,
                                    String source, String sourceRequestId) {
        return "{\"user_id\":" + userId + ",\"reservation_no\":\"" + reservationNo
                + "\",\"outcome\":\"" + outcome + "\",\"prompt_tokens\":" + promptTokens
                + ",\"completion_tokens\":" + completionTokens + ",\"reasoning_tokens\":"
                + reasoningTokens + ",\"cached_tokens\":" + cachedTokens
                + ",\"cache_miss_tokens\":" + cacheMissTokens + ",\"llm_calls\":1,"
                + "\"tool_calls\":0,\"web_calls\":0,\"job_type\":\"" + jobType
                + "\",\"source\":\"" + source + "\",\"source_request_id\":\""
                + sourceRequestId + "\"}";
    }

    private static String zeroUsageBody(long userId, String reservationNo, String outcome,
                                        String source, String sourceRequestId) {
        return "{\"user_id\":" + userId + ",\"reservation_no\":\"" + reservationNo
                + "\",\"outcome\":\"" + outcome + "\",\"prompt_tokens\":0,"
                + "\"completion_tokens\":0,\"reasoning_tokens\":0,\"cached_tokens\":0,"
                + "\"cache_miss_tokens\":0,\"llm_calls\":0,\"tool_calls\":0,\"web_calls\":0,"
                + "\"job_type\":\"chat\",\"source\":\"" + source
                + "\",\"source_request_id\":\"" + sourceRequestId + "\"}";
    }

    private static String finalizeBody(String source, String requestId) {
        return "{\"source\":\"" + source + "\",\"source_request_id\":\"" + requestId + "\"}";
    }

    private static String finalizeBody(String source, String requestId, String reason) {
        return "{\"source\":\"" + source + "\",\"source_request_id\":\"" + requestId
                + "\",\"reason\":\"" + reason + "\"}";
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0L : value;
    }

    private long usageCount(String reservationNo) {
        return count("SELECT COUNT(*) FROM qt_usages WHERE reservation_no = ?", reservationNo);
    }

    private long finalizeAuditCount(long userId) {
        return count("SELECT COUNT(*) FROM common_audit WHERE action = ? AND target_id = ?",
                FINALIZE_ACTION, userId);
    }

    private Map<String, Object> latestFinalizeAudit(long userId) {
        return jdbc.queryForMap("""
                SELECT actor_type, actor_id, action, target_type, target_id, detail_json
                FROM common_audit WHERE action = ? AND target_id = ? ORDER BY id DESC LIMIT 1
                """, FINALIZE_ACTION, userId);
    }

    private double counterCount(String name) {
        return metrics.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }

    private void assertReconOk(String... checks) {
        ReconService.Report report = recon.run("test");
        for (String check : checks) {
            assertTrue(report.diffJson().contains("\"name\":\"" + check + "\",\"ok\":true"),
                    check + " in " + report.diffJson());
        }
    }

    private long upload(String token) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "book.txt", "text/plain",
                "第一章\n内容".getBytes(StandardCharsets.UTF_8));
        String response = mvc.perform(multipart("/api/catalog/books").file(file)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return ((Number) JsonPath.read(response, "$.id")).longValue();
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
}
