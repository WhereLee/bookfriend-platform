package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.core.recon.ReconService;
import com.bookfriend.foundation.quota.service.QuotaService;
import com.bookfriend.foundation.wallet.service.WalletService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class ReconFlowIT {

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
    private AccountService accounts;

    @Autowired
    private WalletService wallet;

    @Autowired
    private QuotaService quota;

    @Autowired
    private ReconService recon;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    @Test
    void reconDetectsMismatchWithoutRepair() {
        User user = accounts.register("reconuser", "Password123", "recon");
        LocalDateTime now = LocalDateTime.now(clock);
        wallet.issueOrderCredits(user.id(), 8801, 100, now);
        var reservation = quota.reserve(user.id(), "s-recon", "m-1", "chat", 50);
        quota.settle(user.id(), new QuotaService.UsageCommand(reservation.reservationNo(),
                "SUCCESS", 4000, 0, 0, 0, 0, 1, 0, 0, "chat", now, null, null));

        ReconService.Report healthy = recon.run("test");
        assertEquals("OK", healthy.status());
        assertEquals(96, wallet.account(user.id()).availableCredits());

        jdbc.update("""
                INSERT INTO wlt_token_entries (txn_id, account_code, direction, amount_credits)
                VALUES (0, 'USER_CREDIT', 'C', 50)
                """);
        ReconService.Report broken = recon.run("test");
        assertEquals("MISMATCH", broken.status());
        assertTrue(broken.diffJson().contains("\"ok\":false"));
        assertEquals("MISMATCH", recon.latestStatus());
        assertEquals(96, wallet.account(user.id()).availableCredits());
    }

    @Test
    void reconDetectsPerUserMismatchThatCancelsGlobally() {
        User first = accounts.register("recona", "Password123", "recona");
        User second = accounts.register("reconb", "Password123", "reconb");
        LocalDateTime now = LocalDateTime.now(clock);
        wallet.issueOrderCredits(first.id(), 8811, 100, now);
        wallet.issueOrderCredits(second.id(), 8812, 100, now);
        try {
            jdbc.update("UPDATE wlt_accounts SET available_credits = available_credits - 50 WHERE user_id = ?", first.id());
            jdbc.update("UPDATE wlt_accounts SET available_credits = available_credits + 50 WHERE user_id = ?", second.id());
            ReconService.Report report = recon.run("test");
            assertEquals("MISMATCH", report.status());
            assertTrue(report.diffJson().contains("\"name\":\"userCreditLedgerConsistency\",\"ok\":false"));
            assertTrue(report.diffJson().contains("\"name\":\"userCreditLotConsistency\",\"ok\":false"));
        } finally {
            jdbc.update("UPDATE wlt_accounts SET available_credits = available_credits + 50 WHERE user_id = ?", first.id());
            jdbc.update("UPDATE wlt_accounts SET available_credits = available_credits - 50 WHERE user_id = ?", second.id());
        }
    }

    @Test
    void reconDetectsPerTxnImbalanceEvenWhenGlobalNetIsZero() {
        User user = accounts.register("recontxn", "Password123", "recontxn");
        LocalDateTime now = LocalDateTime.now(clock);
        String txnA = "RECON-A-" + System.nanoTime();
        String txnB = "RECON-B-" + System.nanoTime();
        try {
            jdbc.update("""
                    INSERT INTO wlt_token_txns
                        (txn_no, type, ref_type, ref_id, user_id, idempotency_key, status, created_at)
                    VALUES (?, 'TEST', 'order', 0, ?, ?, 'POSTED', ?)
                    """, txnA, user.id(), "recon-a:" + txnA, now);
            long aId = jdbc.queryForObject("SELECT id FROM wlt_token_txns WHERE txn_no = ?", Long.class, txnA);
            jdbc.update("INSERT INTO wlt_token_entries (txn_id, account_code, direction, amount_credits) VALUES (?, 'USER_CREDIT', 'D', 100)", aId);
            jdbc.update("""
                    INSERT INTO wlt_token_txns
                        (txn_no, type, ref_type, ref_id, user_id, idempotency_key, status, created_at)
                    VALUES (?, 'TEST', 'order', 0, ?, ?, 'POSTED', ?)
                    """, txnB, user.id(), "recon-b:" + txnB, now);
            long bId = jdbc.queryForObject("SELECT id FROM wlt_token_txns WHERE txn_no = ?", Long.class, txnB);
            jdbc.update("INSERT INTO wlt_token_entries (txn_id, account_code, direction, amount_credits) VALUES (?, 'USER_CREDIT', 'C', 100)", bId);
            ReconService.Report report = recon.run("test");
            assertEquals("MISMATCH", report.status());
            assertTrue(report.diffJson().contains("\"name\":\"tokenTxnsBalanced\",\"ok\":false"));
        } finally {
            jdbc.update("DELETE e FROM wlt_token_entries e JOIN wlt_token_txns t ON e.txn_id = t.id WHERE t.txn_no IN (?, ?)", txnA, txnB);
            jdbc.update("DELETE FROM wlt_token_txns WHERE txn_no IN (?, ?)", txnA, txnB);
        }
    }

    @Test
    void concurrentDailyRunsOnlyOnceAcrossInstances() throws Exception {
        Long before = jdbc.queryForObject(
                "SELECT COUNT(*) FROM recon_reports WHERE scope = 'daily'", Long.class);
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
        try {
            for (int index = 0; index < 2; index++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    recon.daily();
                    return null;
                }));
            }
            assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS));
            go.countDown();
            for (java.util.concurrent.Future<?> future : futures) {
                future.get(20, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        Long after = jdbc.queryForObject(
                "SELECT COUNT(*) FROM recon_reports WHERE scope = 'daily'", Long.class);
        assertEquals(before + 1, after);
    }

    @Test
    void reconDetectsTamperedLateUsageOnExpiredReservation() {
        User user = accounts.register("reconlate", "Password123", "reconlate");
        LocalDateTime now = LocalDateTime.now(clock);
        wallet.issueOrderCredits(user.id(), 8831, 100, now);
        var reservation = quota.reserve(user.id(), "s-recon-late", "m-1", "chat", 80);
        jdbc.update("UPDATE qt_reservations SET expires_at = ? WHERE reservation_no = ?",
                now.minusMinutes(1), reservation.reservationNo());
        quota.expireExpired(now);
        var settled = quota.settle(user.id(), new QuotaService.UsageCommand(
                reservation.reservationNo(), "SUCCESS", 8000, 0, 0, 0, 0, 1, 0, 0,
                "chat", now, null, null));
        assertEquals("EXPIRED", settled.status());
        assertEquals(8, settled.actualCredits());
        ReconService.Report before = recon.run("test");
        assertTrue(before.diffJson().contains("\"name\":\"usageDetailConsistency\",\"ok\":true"));
        try {
            jdbc.update("UPDATE qt_usages SET actual_credits = actual_credits + 1 WHERE reservation_no = ?",
                    reservation.reservationNo());
            ReconService.Report report = recon.run("test");
            assertTrue(report.diffJson().contains("\"name\":\"usageDetailConsistency\",\"ok\":false"));
        } finally {
            jdbc.update("UPDATE qt_usages SET actual_credits = actual_credits - 1 WHERE reservation_no = ?",
                    reservation.reservationNo());
        }
    }

    @Test
    void reconDetectsExpiredReservationWithoutReportedUsageAfterGrace() {
        User user = accounts.register("reconunreported", "Password123", "reconunreported");
        LocalDateTime now = LocalDateTime.now(clock);
        wallet.issueOrderCredits(user.id(), 8832, 100, now);
        var reservation = quota.reserve(user.id(), "s-recon-unreported", "m-1", "chat", 10);
        try {
            jdbc.update("UPDATE qt_reservations SET expires_at = ? WHERE reservation_no = ?",
                    now.minusMinutes(1), reservation.reservationNo());
            quota.expireExpired(now);
            jdbc.update("UPDATE qt_reservations SET settled_at = ? WHERE reservation_no = ?",
                    now.minusMinutes(11), reservation.reservationNo());
            ReconService.Report report = recon.run("test");
            assertEquals("MISMATCH", report.status());
            assertTrue(report.diffJson().contains(
                    "\"name\":\"expiredUnreportedReservations\",\"ok\":false"));
        } finally {
            jdbc.update("DELETE FROM qt_reservations WHERE reservation_no = ?",
                    reservation.reservationNo());
        }
    }

    @Test
    void reconDetectsZeroEntryTransaction() {
        User user = accounts.register("reconzero", "Password123", "reconzero");
        LocalDateTime now = LocalDateTime.now(clock);
        String txnNo = "RECON-ZERO-" + System.nanoTime();
        try {
            jdbc.update("""
                    INSERT INTO wlt_token_txns
                        (txn_no, type, ref_type, ref_id, user_id, idempotency_key, status, created_at)
                    VALUES (?, 'TEST', 'order', 0, ?, ?, 'POSTED', ?)
                    """, txnNo, user.id(), "recon-zero:" + txnNo, now);
            ReconService.Report report = recon.run("test");
            assertTrue(report.diffJson().contains("\"name\":\"tokenTxnsBalanced\",\"ok\":false"));
        } finally {
            jdbc.update("DELETE FROM wlt_token_txns WHERE txn_no = ?", txnNo);
        }
    }

    @Test
    void reconDetectsNonActiveLotWithRemainingCredits() {
        User user = accounts.register("reconlot", "Password123", "reconlot");
        LocalDateTime now = LocalDateTime.now(clock);
        wallet.issueOrderCredits(user.id(), 8840, 100, now);
        try {
            jdbc.update("UPDATE wlt_credit_lots SET status = 'DEPLETED' WHERE source_order_id = ?",
                    8840L);
            ReconService.Report report = recon.run("test");
            assertTrue(report.diffJson().contains(
                    "\"name\":\"creditLotStatusConsistency\",\"ok\":false"));
        } finally {
            jdbc.update("UPDATE wlt_credit_lots SET status = 'ACTIVE' WHERE source_order_id = ?",
                    8840L);
        }
    }

    @Test
    void reconDetectsReservationPricingSnapshotMismatch() {
        User user = accounts.register("reconprice", "Password123", "reconprice");
        LocalDateTime now = LocalDateTime.now(clock);
        wallet.issueOrderCredits(user.id(), 8841, 100, now);
        jdbc.update("""
                INSERT INTO qt_pricing_rules
                    (provider, model, input_credits_per_k, output_credits_per_k,
                     reasoning_credits_per_k, cached_credits_per_k, effective_from, active, created_at)
                VALUES ('recp', 'm1', 10, 0, 0, 0, '2026-01-01 00:00:00', TRUE, ?)
                """, now);
        var reservation = quota.reserve(user.id(), "s-recon-price", "m-1", "chat", 0,
                "recp", "m1", 1000, 0);
        quota.settle(user.id(), new QuotaService.UsageCommand(reservation.reservationNo(),
                "SUCCESS", 2000, 0, 0, 0, 0, 1, 0, 0, "chat", now, "recp", "m1"));
        try {
            jdbc.update("""
                    UPDATE qt_reservations SET input_credits_per_k = input_credits_per_k + 1
                    WHERE reservation_no = ?
                    """, reservation.reservationNo());
            ReconService.Report report = recon.run("test");
            assertTrue(report.diffJson().contains(
                    "\"name\":\"reservationUsagePricingConsistency\",\"ok\":false"));
        } finally {
            jdbc.update("""
                    UPDATE qt_reservations SET input_credits_per_k = input_credits_per_k - 1
                    WHERE reservation_no = ?
                    """, reservation.reservationNo());
        }
    }

    @Test
    void reconDetectsUsageDetailMismatch() {
        User user = accounts.register("reconusage", "Password123", "reconusage");
        LocalDateTime now = LocalDateTime.now(clock);
        wallet.issueOrderCredits(user.id(), 8821, 100, now);
        var reservation = quota.reserve(user.id(), "s-recon-usage", "m-1", "chat", 10);
        quota.settle(user.id(), new QuotaService.UsageCommand(reservation.reservationNo(),
                "SUCCESS", 1000, 0, 0, 0, 0, 1, 0, 0, "chat", now, null, null));
        try {
            jdbc.update("UPDATE qt_usages SET actual_credits = actual_credits + 1 WHERE reservation_no = ?",
                    reservation.reservationNo());
            ReconService.Report report = recon.run("test");
            assertEquals("MISMATCH", report.status());
            assertTrue(report.diffJson().contains("\"name\":\"usageDetailConsistency\",\"ok\":false"));
        } finally {
            jdbc.update("UPDATE qt_usages SET actual_credits = actual_credits - 1 WHERE reservation_no = ?",
                    reservation.reservationNo());
        }
    }

    @Test
    void reconAcceptsLegacyReasoningSnapshotAndCurrentPricingRows() {
        User user = accounts.register("reconlegacy", "Password123", "reconlegacy");
        LocalDateTime now = LocalDateTime.now(clock);
        wallet.issueOrderCredits(user.id(), 8861, 100, now);
        Long legacyRuleId = jdbc.queryForObject("""
                SELECT id FROM qt_pricing_rules
                WHERE provider = 'mimo' AND model = 'mimo-v2.6-flash'
                  AND effective_from = '2026-01-01 00:00:00'
                """, Long.class);
        assertEquals(Boolean.FALSE, jdbc.queryForObject(
                "SELECT active FROM qt_pricing_rules WHERE id = ?", Boolean.class, legacyRuleId));

        var legacy = quota.reserve(user.id(), "s-recon-legacy", "m-1", "chat", 0,
                "mimo", "mimo-v2.6-flash", 1000, 1000);
        assertEquals(3, legacy.reservedCredits());
        jdbc.update("""
                UPDATE qt_reservations
                SET pricing_rule_id = ?, input_credits_per_k = 1, output_credits_per_k = 2,
                    reasoning_credits_per_k = 2, cached_credits_per_k = 0
                WHERE reservation_no = ?
                """, legacyRuleId, legacy.reservationNo());
        var legacySettled = quota.settle(user.id(), new QuotaService.UsageCommand(
                legacy.reservationNo(), "SUCCESS", 1000, 2000, 1500, 0, 0, 1, 0, 0,
                "chat", now, "mimo", "mimo-v2.6-flash"));
        assertEquals("SETTLED", legacySettled.status());
        assertEquals(8, legacySettled.actualCredits());
        var legacyUsage = jdbc.queryForMap("""
                SELECT pricing_rule_id, reasoning_credits_per_k, actual_credits
                FROM qt_usages WHERE reservation_no = ?
                """, legacy.reservationNo());
        assertEquals(legacyRuleId.longValue(),
                ((Number) legacyUsage.get("pricing_rule_id")).longValue());
        assertEquals(2L, ((Number) legacyUsage.get("reasoning_credits_per_k")).longValue());
        assertEquals(8L, ((Number) legacyUsage.get("actual_credits")).longValue());

        var current = quota.reserve(user.id(), "s-recon-legacy", "m-2", "chat", 0,
                "mimo", "mimo-v2.6-flash", 1000, 1000);
        assertEquals(3, current.reservedCredits());
        assertEquals(0L, current.reasoningCreditsPerK());
        var currentSettled = quota.settle(user.id(), new QuotaService.UsageCommand(
                current.reservationNo(), "SUCCESS", 1000, 2000, 1500, 0, 0, 1, 0, 0,
                "chat", now, "mimo", "mimo-v2.6-flash"));
        assertEquals("SETTLED", currentSettled.status());
        assertEquals(5, currentSettled.actualCredits());
        var currentUsage = jdbc.queryForMap("""
                SELECT reasoning_credits_per_k, actual_credits FROM qt_usages
                WHERE reservation_no = ?
                """, current.reservationNo());
        assertEquals(0L, ((Number) currentUsage.get("reasoning_credits_per_k")).longValue());
        assertEquals(5L, ((Number) currentUsage.get("actual_credits")).longValue());

        ReconService.Report report = recon.run("test");
        assertTrue(report.diffJson().contains("\"name\":\"usagePriceConsistency\",\"ok\":true"));
        assertTrue(report.diffJson().contains(
                "\"name\":\"reservationUsagePricingConsistency\",\"ok\":true"));
        assertTrue(report.diffJson().contains("\"name\":\"usageDetailConsistency\",\"ok\":true"));
        assertTrue(report.diffJson().contains("\"name\":\"settledReservationUsage\",\"ok\":true"));
        assertEquals(87, wallet.account(user.id()).availableCredits());
    }
}
