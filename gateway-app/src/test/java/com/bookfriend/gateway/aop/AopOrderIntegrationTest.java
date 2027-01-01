package com.bookfriend.gateway.aop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.id.Tokens;
import com.bookfriend.gateway.support.DbCleanup;
import com.bookfriend.gateway.wallet.aop.WalletMutation;
import com.bookfriend.gateway.wallet.service.WalletService;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Behavioural tests for the aspect chain order: @AuditLog (100) → @Idempotent (200) →
 * @Transactional (300) → @WalletMutation (400). All assertions go through real Spring proxies.
 */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
@Import(AopOrderIntegrationTest.TestBeans.class)
class AopOrderIntegrationTest {

    @Autowired
    DemoTargetService target;

    @Autowired
    TxlessMutationService txlessService;

    @Autowired
    WalletService walletService;

    @Autowired
    JdbcTemplate jdbc;

    private long userId;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM audit_logs WHERE action = 'TEST_ACTION'");
        jdbc.update("DELETE FROM idempotency_keys WHERE scope = 'aop_test'");
        String email = "aop-" + java.util.UUID.randomUUID() + "@it.example.test";
        jdbc.update(
                "INSERT INTO users (email, password_hash, role, status, created_at, updated_at) "
                        + "VALUES (?, '{bcrypt}$2a$12$abcdefghijklmnopqrstuv', 'READER', 'ACTIVE', NOW(3), NOW(3))",
                email);
        userId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update(
                "INSERT INTO wallets (user_id, sub_balance_micros, sub_held_micros, pack_balance_micros, "
                        + "pack_held_micros, version, updated_at) VALUES (?, 0, 0, 0, 0, 0, NOW(3))",
                userId);
        target.reset();
    }

    @AfterEach
    void cleanUp() {
        DbCleanup.deleteUser(jdbc, userId);
    }

    @Test
    void successRunsInsideTransactionWithReservationVisibleAndReplaysOnDuplicateKey() {
        assertThat(AopUtils.isAopProxy(target)).isTrue();
        assertThat(AopUtils.isAopProxy(walletService)).isTrue();

        String result = target.perform(userId, "target-1", "key-success", false);

        assertThat(result).isEqualTo("ok:target-1");
        assertThat(target.executedCount()).isEqualTo(1);
        assertThat(target.lastTxActive()).isTrue();
        assertThat(target.lastReservationStatus()).isEqualTo("IN_PROGRESS");
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM idempotency_keys WHERE scope = 'aop_test' AND key_hash = ?",
                        String.class,
                        Tokens.sha256Hex("key-success")))
                .isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject(
                        "SELECT CAST(after_json AS CHAR) FROM audit_logs WHERE action = 'TEST_ACTION' "
                                + "AND target_id = 'target-1' ORDER BY id DESC LIMIT 1",
                        String.class))
                .isEqualTo("{\"result\": \"SUCCESS\"}");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'TEST_ACTION' AND target_id = 'target-1'",
                        Integer.class))
                .isEqualTo(1);
        String replay = target.perform(userId, "target-1", "key-success", false);
        assertThat(replay).isEqualTo("ok:target-1");
        assertThat(target.executedCount()).isEqualTo(1);
    }

    @Test
    void failingBusinessMethodLeavesFailedAuditAndRetryableIdempotencyKey() {
        assertThatThrownBy(() -> target.perform(userId, "target-fail", "key-fail", true))
                .isInstanceOfSatisfying(
                        ApiException.class, ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.CONFLICT));

        assertThat(jdbc.queryForObject(
                        "SELECT CAST(after_json AS CHAR) FROM audit_logs WHERE action = 'TEST_ACTION' "
                                + "AND target_id = 'target-fail' ORDER BY id DESC LIMIT 1",
                        String.class))
                .contains("\"result\": \"FAILED\"")
                .contains("CONFLICT");
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM idempotency_keys WHERE scope = 'aop_test' AND key_hash = ?",
                        String.class,
                        Tokens.sha256Hex("key-fail")))
                .isEqualTo("FAILED");
        // wallet invariants untouched by the rolled-back transaction
        assertThat(jdbc.queryForObject("SELECT sub_balance_micros FROM wallets WHERE user_id = ?", Long.class, userId))
                .isZero();

        String retried = target.perform(userId, "target-fail", "key-fail", false);
        assertThat(retried).isEqualTo("ok:target-fail");
        assertThat(target.executedCount()).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM idempotency_keys WHERE scope = 'aop_test' AND key_hash = ?",
                        String.class,
                        Tokens.sha256Hex("key-fail")))
                .isEqualTo("COMPLETED");
    }

    @Test
    void auditWrapsIdempotentSoInProgressRejectionIsStillAudited() {
        jdbc.update(
                "INSERT INTO idempotency_keys (user_id, scope, key_hash, status, expires_at, created_at, updated_at) "
                        + "VALUES (?, 'aop_test', ?, 'IN_PROGRESS', ?, NOW(3), NOW(3))",
                userId,
                Tokens.sha256Hex("busy-key"),
                java.sql.Timestamp.from(Instant.now().plusSeconds(600)));

        assertThatThrownBy(() -> target.perform(userId, "target-busy", "busy-key", false))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.IDEMPOTENCY_IN_PROGRESS);
                    assertThat(ex.retryAfterSeconds()).isEqualTo(1);
                });
        assertThat(target.executedCount()).isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'TEST_ACTION' AND target_id = 'target-busy' "
                                + "AND CAST(after_json AS CHAR) LIKE '%IDEMPOTENCY_IN_PROGRESS%'",
                        Integer.class))
                .isEqualTo(1);
    }

    @Test
    void walletMutationGuardRejectsCallsWithoutAnActiveTransaction() {
        assertThatThrownBy(() -> txlessService.touch(userId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("@WalletMutation requires an active transaction");
    }

    /** Non-final test bean with the full annotation chain applied on one method. */
    public static class DemoTargetService {

        final AtomicInteger executed = new AtomicInteger();
        volatile boolean lastTxActive;
        volatile String lastReservationStatus;
        private final JdbcTemplate jdbc;

        public DemoTargetService(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        void reset() {
            executed.set(0);
            lastTxActive = false;
            lastReservationStatus = null;
        }

        public int executedCount() {
            return executed.get();
        }

        public boolean lastTxActive() {
            return lastTxActive;
        }

        public String lastReservationStatus() {
            return lastReservationStatus;
        }

        @AuditLog(action = "TEST_ACTION", targetType = "TEST_TARGET", targetId = "#targetId", before = "#fail")
        @Idempotent(scope = "aop_test", key = "#idemKey")
        @Transactional(rollbackFor = Exception.class)
        @WalletMutation
        public String perform(long userId, String targetId, String idemKey, boolean fail) {
            executed.incrementAndGet();
            lastTxActive = TransactionSynchronizationManager.isActualTransactionActive();
            lastReservationStatus = jdbc.queryForObject(
                    "SELECT status FROM idempotency_keys WHERE scope = 'aop_test' AND key_hash = ?",
                    String.class,
                    Tokens.sha256Hex(idemKey));
            if (fail) {
                throw new ApiException(ErrorCode.CONFLICT, "boom");
            }
            return "ok:" + targetId;
        }
    }

    /** Non-final test bean with only @WalletMutation (no transaction, no inner guard). */
    public static class TxlessMutationService {

        @WalletMutation
        public void touch(long userId) {
            // deliberately empty: the aspect alone must reject the missing transaction
        }
    }

    @TestConfiguration
    static class TestBeans {

        @Bean
        DemoTargetService demoTargetService(JdbcTemplate jdbc) {
            return new DemoTargetService(jdbc);
        }

        @Bean
        TxlessMutationService txlessMutationService() {
            return new TxlessMutationService();
        }
    }
}
