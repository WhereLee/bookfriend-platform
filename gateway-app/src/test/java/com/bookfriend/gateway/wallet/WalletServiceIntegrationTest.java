package com.bookfriend.gateway.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.gateway.service.HoldSweeper;
import com.bookfriend.gateway.reconciliation.service.ReconciliationDiffService;
import com.bookfriend.gateway.support.DbCleanup;
import com.bookfriend.gateway.wallet.mapper.HoldMapper;
import com.bookfriend.gateway.wallet.mapper.LedgerMapper;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.Bucket;
import com.bookfriend.gateway.wallet.model.HoldOutcome;
import com.bookfriend.gateway.wallet.model.SettlementResult;
import com.bookfriend.gateway.wallet.model.WalletRow;
import com.bookfriend.gateway.wallet.service.SettleInvariantViolationException;
import com.bookfriend.gateway.wallet.service.WalletService;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Real MySQL integration tests for the two-bucket wallet, double-entry ledger and hold state machine. */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
class WalletServiceIntegrationTest {

    @Autowired
    WalletService walletService;

    @Autowired
    WalletMapper walletMapper;

    @Autowired
    HoldMapper holdMapper;

    @Autowired
    LedgerMapper ledgerMapper;

    @Autowired
    UserMapper userMapper;

    @Autowired
    HoldSweeper holdSweeper;

    @Autowired
    ReconciliationDiffService reconciliationDiffService;

    @Autowired
    JdbcTemplate jdbc;

    private final List<Long> users = new ArrayList<>();
    private final List<String> requestIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        requestIds.forEach(
                requestId -> jdbc.update("DELETE FROM reconciliation_items WHERE request_id = ?", requestId));
        users.forEach(userId -> DbCleanup.deleteUser(jdbc, userId));
    }

    @Test
    void grantHoldSettleReleasesRemainderAndBalancesMatchLedger() {
        long userId = newUser();
        walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(1_000), "TEST_GRANT", "seed");
        String requestId = newRequestId();
        HoldOutcome hold = walletService.hold(
                userId, requestId, Micros.of(400), Instant.now().plusSeconds(600));
        assertThat(hold.subHoldMicros().amount()).isEqualTo(400L);
        assertThat(hold.packHoldMicros().amount()).isZero();
        WalletRow duringHold = walletMapper.selectByUserId(userId);
        assertThat(duringHold.getSubBalanceMicros().amount()).isEqualTo(1_000L);
        assertThat(duringHold.getSubHeldMicros().amount()).isEqualTo(400L);

        SettlementResult result = walletService.settle(userId, requestId, Micros.of(150));
        assertThat(result.outcome()).isEqualTo("SETTLED");
        WalletRow after = walletMapper.selectByUserId(userId);
        assertThat(after.getSubBalanceMicros().amount()).isEqualTo(850L);
        assertThat(after.getSubHeldMicros().amount()).isZero();
        assertThat(after.getPackHeldMicros().amount()).isZero();
        assertThat(holdMapper.selectByRequestId(requestId).getStatus()).isEqualTo("SETTLED");
        assertConsumptionEntries(requestId, 2);
        assertBalancedAndReconciled(userId);
    }

    @Test
    void holdSpillsIntoPackBucketAndSettleCrossesBuckets() {
        long userId = newUser();
        walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(1_000), "TEST_GRANT", "sub");
        walletService.applyGrant(userId, Bucket.PACK, Micros.of(500), "TEST_GRANT", "pack");
        String requestId = newRequestId();
        HoldOutcome hold = walletService.hold(
                userId, requestId, Micros.of(1_200), Instant.now().plusSeconds(600));
        assertThat(hold.subHoldMicros().amount()).isEqualTo(1_000L);
        assertThat(hold.packHoldMicros().amount()).isEqualTo(200L);
        WalletRow held = walletMapper.selectByUserId(userId);
        assertThat(held.getSubHeldMicros().amount()).isEqualTo(1_000L);
        assertThat(held.getPackHeldMicros().amount()).isEqualTo(200L);

        walletService.settle(userId, requestId, Micros.of(1_100));
        WalletRow after = walletMapper.selectByUserId(userId);
        assertThat(after.getSubBalanceMicros().amount()).isZero();
        assertThat(after.getSubHeldMicros().amount()).isZero();
        assertThat(after.getPackBalanceMicros().amount()).isEqualTo(400L);
        assertThat(after.getPackHeldMicros().amount()).isZero();
        assertConsumptionEntries(requestId, 3);
        assertBalancedAndReconciled(userId);
    }

    @Test
    void insufficientAvailableBalanceIsRejectedWithoutSideEffects() {
        long userId = newUser();
        walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(300), "TEST_GRANT", "seed");
        String requestId = newRequestId();
        assertThatThrownBy(() -> walletService.hold(
                        userId, requestId, Micros.of(301), Instant.now().plusSeconds(60)))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).errorCode()).isEqualTo(ErrorCode.INSUFFICIENT_BALANCE));
        WalletRow wallet = walletMapper.selectByUserId(userId);
        assertThat(wallet.getSubHeldMicros().amount()).isZero();
        assertThat(holdMapper.selectByRequestId(requestId)).isNull();
    }

    @Test
    void settleAndReleaseAreIdempotent() {
        long userId = newUser();
        walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(1_000), "TEST_GRANT", "seed");
        String settledRequest = newRequestId();
        walletService.hold(userId, settledRequest, Micros.of(200), Instant.now().plusSeconds(600));
        assertThat(walletService.settle(userId, settledRequest, Micros.of(100)).outcome())
                .isEqualTo("SETTLED");
        SettlementResult replay = walletService.settle(userId, settledRequest, Micros.of(100));
        assertThat(replay.outcome()).isEqualTo("ALREADY_CLOSED");
        assertThat(replay.holdStatus()).isEqualTo("SETTLED");
        assertThat(walletService.release(userId, settledRequest)).isFalse();
        assertThat(walletMapper.selectByUserId(userId).getSubBalanceMicros().amount())
                .isEqualTo(900L);
        assertConsumptionEntries(settledRequest, 2);

        String releasedRequest = newRequestId();
        walletService.hold(
                userId, releasedRequest, Micros.of(250), Instant.now().plusSeconds(600));
        assertThat(walletService.release(userId, releasedRequest)).isTrue();
        assertThat(walletService.release(userId, releasedRequest)).isFalse();
        WalletRow afterRelease = walletMapper.selectByUserId(userId);
        assertThat(afterRelease.getSubBalanceMicros().amount()).isEqualTo(900L);
        assertThat(afterRelease.getSubHeldMicros().amount()).isZero();
        assertThat(holdMapper.selectByRequestId(releasedRequest).getStatus()).isEqualTo("RELEASED");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ledger_entries WHERE request_id = ?", Integer.class, releasedRequest))
                .isZero();
        assertBalancedAndReconciled(userId);
    }

    @Test
    void settleAboveHoldChargesExtraFromAvailableInsteadOfWritingOff() {
        long userId = newUser();
        walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(1_000), "TEST_GRANT", "seed");
        String requestId = newRequestId();
        walletService.hold(userId, requestId, Micros.of(300), Instant.now().plusSeconds(600));

        // Real cost (500) exceeds the hold (300): release the hold, charge the 200 excess from the
        // available balance instead of failing with a write-off.
        SettlementResult result = walletService.settle(userId, requestId, Micros.of(500));
        assertThat(result.settled()).isTrue();
        WalletRow after = walletMapper.selectByUserId(userId);
        assertThat(after.getSubBalanceMicros().amount()).isEqualTo(500L);
        assertThat(after.getSubHeldMicros().amount()).isZero();
        assertConsumptionEntries(requestId, 2);
        assertBalancedAndReconciled(userId);
    }

    @Test
    void settleAboveHoldAndBalanceChargesWhatIsAvailable() {
        long userId = newUser();
        walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(1_000), "TEST_GRANT", "seed");
        String requestId = newRequestId();
        walletService.hold(userId, requestId, Micros.of(800), Instant.now().plusSeconds(600));

        // Cost 1_500 > hold 800 and only 200 remains available: collect the full 1_000 available.
        SettlementResult result = walletService.settle(userId, requestId, Micros.of(1_500));
        assertThat(result.settled()).isTrue();
        WalletRow after = walletMapper.selectByUserId(userId);
        assertThat(after.getSubBalanceMicros().amount()).isZero();
        assertThat(after.getSubHeldMicros().amount()).isZero();
        assertBalancedAndReconciled(userId);
    }

    @Test
    void invariantViolationRollsBackAndKeepsHoldHeld() {
        long userId = newUser();
        walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(1_000), "TEST_GRANT", "seed");
        String requestId = newRequestId();
        walletService.hold(userId, requestId, Micros.of(300), Instant.now().plusSeconds(600));
        // corrupt the frozen column so the guarded conditional UPDATE must affect zero rows
        jdbc.update("UPDATE wallets SET sub_held_micros = 0 WHERE user_id = ?", userId);
        assertThatThrownBy(() -> walletService.settle(userId, requestId, Micros.of(100)))
                .isInstanceOf(SettleInvariantViolationException.class);
        assertThat(holdMapper.selectByRequestId(requestId).getStatus()).isEqualTo("HELD");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ledger_entries e JOIN ledger_accounts a ON e.account_id = a.id "
                                + "WHERE a.user_id = ? AND e.request_id = ?",
                        Integer.class,
                        userId,
                        requestId))
                .isZero();
        assertThat(walletMapper.selectByUserId(userId).getSubBalanceMicros().amount())
                .isEqualTo(1_000L);
    }

    @Test
    void lateSettlementAfterExpiryRecordsDiffWithoutCharging() {
        long userId = newUser();
        walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(1_000), "TEST_GRANT", "seed");
        String requestId = newRequestId();
        insertHeldRequestRow(requestId, userId, 200);
        walletService.hold(userId, requestId, Micros.of(200), Instant.now().plusSeconds(600));
        jdbc.update(
                "UPDATE holds SET expires_at = ? WHERE request_id = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(5)),
                requestId);
        assertThat(holdSweeper.sweepExpired()).isGreaterThanOrEqualTo(1);
        assertThat(holdMapper.selectByRequestId(requestId).getStatus()).isEqualTo("EXPIRED");
        assertThat(walletMapper.selectByUserId(userId).getSubHeldMicros().amount())
                .isZero();

        SettlementResult late = walletService.settle(userId, requestId, Micros.of(80));
        assertThat(late.outcome()).isEqualTo("ALREADY_CLOSED");
        assertThat(late.holdStatus()).isEqualTo("EXPIRED");
        reconciliationDiffService.recordLateUsage(requestId, userId, 80L, "test late usage");
        // PAY-15: a repeated late-usage report in the same run is deduplicated by stable dedupe key.
        reconciliationDiffService.recordLateUsage(requestId, userId, 80L, "duplicate late usage");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM reconciliation_items WHERE request_id = ? "
                                + "AND type = 'LATE_USAGE_UNSETTLED' AND status = 'OPEN' AND diff_micros = 80",
                        Integer.class,
                        requestId))
                .isEqualTo(1);
        assertThat(walletMapper.selectByUserId(userId).getSubBalanceMicros().amount())
                .isEqualTo(1_000L);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ledger_entries e JOIN ledger_accounts a ON e.account_id = a.id "
                                + "WHERE a.user_id = ? AND e.request_id = ?",
                        Integer.class,
                        userId,
                        requestId))
                .isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT settle_status FROM chat_requests WHERE request_id = ?", String.class, requestId))
                .isEqualTo("RELEASED");
        assertThat(jdbc.queryForObject(
                        "SELECT error_code FROM chat_requests WHERE request_id = ?", String.class, requestId))
                .isEqualTo("HOLD_EXPIRED");
        assertThat(holdSweeper.sweepExpired()).isZero();
        assertBalancedAndReconciled(userId);
    }

    @Test
    void concurrentHoldsOnOneWalletNeverOverdraw() throws Exception {
        long userId = newUser();
        walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(1_000), "TEST_GRANT", "seed");
        int threads = 40;
        int holdSize = 100;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger insufficient = new AtomicInteger();
        List<String> winners = java.util.Collections.synchronizedList(new ArrayList<>());
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            ids.add(newRequestId());
        }
        for (int i = 0; i < threads; i++) {
            String requestId = ids.get(i);
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    walletService.hold(
                            userId,
                            requestId,
                            Micros.of(holdSize),
                            Instant.now().plusSeconds(600));
                    succeeded.incrementAndGet();
                    winners.add(requestId);
                } catch (ApiException e) {
                    if (e.errorCode() == ErrorCode.INSUFFICIENT_BALANCE) {
                        insufficient.incrementAndGet();
                    } else {
                        throw e;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        long startedAt = System.nanoTime();
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;

        assertThat(succeeded.get()).isEqualTo(10);
        assertThat(insufficient.get()).isEqualTo(30);
        WalletRow afterHolds = walletMapper.selectByUserId(userId);
        assertThat(afterHolds.getSubHeldMicros().amount()).isEqualTo(1_000L);
        assertThat(afterHolds.getSubBalanceMicros().amount()).isEqualTo(1_000L);
        assertThat(afterHolds.getSubHeldMicros().amount())
                .isLessThanOrEqualTo(afterHolds.getSubBalanceMicros().amount());
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM holds WHERE user_id = ? AND status = 'HELD'", Integer.class, userId))
                .isEqualTo(10);

        for (String winner : winners) {
            walletService.settle(userId, winner, Micros.of(60));
        }
        WalletRow afterSettle = walletMapper.selectByUserId(userId);
        assertThat(afterSettle.getSubBalanceMicros().amount()).isEqualTo(400L);
        assertThat(afterSettle.getSubHeldMicros().amount()).isZero();
        assertBalancedAndReconciled(userId);
        System.out.println("concurrent hold benchmark: threads=" + threads + " elapsedMs=" + elapsedMs);
    }

    @Test
    void ledgerMapperNeverExposesMutatingMethods() {
        for (Method method : LedgerMapper.class.getDeclaredMethods()) {
            String name = method.getName().toLowerCase(java.util.Locale.ROOT);
            assertThat(name)
                    .as("ledger must stay append-only: %s", method.getName())
                    .doesNotContain("update")
                    .doesNotContain("delete")
                    .doesNotContain("remove");
        }
        Class<?> mapper = LedgerMapper.class;
        assertThat(mapper.getDeclaredMethods().length).isPositive();
    }

    @Test
    void concurrentSettlesAcrossWalletsDoNotDeadlockOrBreakLedger() throws Exception {
        int userCount = 8;
        int operationsPerUser = 15;
        List<Long> walletUsers = new ArrayList<>();
        for (int u = 0; u < userCount; u++) {
            long userId = newUser();
            walletUsers.add(userId);
            walletService.applyGrant(userId, Bucket.PACK, Micros.of(10_000), "TEST_GRANT", "concurrent-settle");
        }
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
        try {
            for (long userId : walletUsers) {
                for (int op = 0; op < operationsPerUser; op++) {
                    String requestId = newRequestId();
                    futures.add(pool.submit(() -> {
                        start.await();
                        walletService.hold(
                                userId, requestId, Micros.of(200), Instant.now().plusSeconds(600));
                        walletService.settle(userId, requestId, Micros.of(100));
                        return null;
                    }));
                }
            }
            start.countDown();
            for (java.util.concurrent.Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        for (long userId : walletUsers) {
            WalletRow wallet = walletMapper.selectByUserId(userId);
            assertThat(wallet.getPackBalanceMicros().amount()).isEqualTo(10_000L - operationsPerUser * 100L);
            assertThat(wallet.getPackHeldMicros().amount()).isZero();
            assertBalancedAndReconciled(userId);
        }
    }

    private long newUser() {
        UserRow user = new UserRow();
        user.setEmail("wallet-" + UUID.randomUUID() + "@it.example.test");
        user.setPasswordHash("{bcrypt}$2a$12$abcdefghijklmnopqrstuv");
        user.setRole("READER");
        user.setStatus("ACTIVE");
        user.setCreatedAt(Instant.now());
        user.setUpdatedAt(Instant.now());
        userMapper.insert(user);
        WalletRow wallet = new WalletRow();
        wallet.setUserId(user.getId());
        wallet.setUpdatedAt(Instant.now());
        walletMapper.insert(wallet);
        users.add(user.getId());
        return user.getId();
    }

    private String newRequestId() {
        String requestId =
                "bfreq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
        requestIds.add(requestId);
        return requestId;
    }

    @Test
    void releasingAnotherUsersHoldIsRejectedWithoutStateChange() {
        long owner = newUser();
        long other = newUser();
        walletService.applyGrant(owner, Bucket.SUBSCRIPTION, Micros.of(1_000), "TEST_GRANT", "seed");
        String requestId = newRequestId();
        walletService.hold(owner, requestId, Micros.of(200), Instant.now().plusSeconds(600));
        assertThatThrownBy(() -> walletService.release(other, requestId))
                .isInstanceOf(SettleInvariantViolationException.class);
        assertThat(holdMapper.selectByRequestId(requestId).getStatus()).isEqualTo("HELD");
        assertThat(walletMapper.selectByUserId(owner).getSubHeldMicros().amount())
                .isEqualTo(200L);
    }

    @Test
    void renewingHoldExtendsExpirySoSweeperLeavesItHeld() {
        long userId = newUser();
        walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(1_000), "TEST_GRANT", "seed");
        String requestId = newRequestId();
        walletService.hold(userId, requestId, Micros.of(200), Instant.now().plusSeconds(2));
        Instant extended = Instant.now().plusSeconds(900);
        assertThat(walletService.renewHold(userId, requestId, extended)).isTrue();
        assertThat(holdMapper.selectByRequestId(requestId).getExpiresAt())
                .isAfter(Instant.now().plusSeconds(600));
        // Renewal only ever moves the expiry forward, and only for the owning user.
        assertThat(walletService.renewHold(userId, requestId, Instant.now().plusSeconds(10)))
                .isFalse();
        assertThat(walletService.renewHold(
                        userId + 999_999L, requestId, Instant.now().plusSeconds(1_200)))
                .isFalse();
        holdSweeper.sweepExpired();
        assertThat(holdMapper.selectByRequestId(requestId).getStatus()).isEqualTo("HELD");
        assertThat(walletService.settle(userId, requestId, Micros.of(100)).settled())
                .isTrue();
    }

    @Test
    void concurrentSweepAndSettleRoundTheExpiryBoundary() throws Exception {
        int rounds = 20;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < rounds; i++) {
                long userId = newUser();
                walletService.applyGrant(userId, Bucket.SUBSCRIPTION, Micros.of(1_000), "TEST_GRANT", "seed");
                String requestId = newRequestId();
                insertHeldRequestRow(requestId, userId, 300);
                walletService.hold(
                        userId, requestId, Micros.of(300), Instant.now().minusSeconds(1));
                CountDownLatch start = new CountDownLatch(1);
                java.util.concurrent.Future<?> sweep = pool.submit(() -> {
                    start.await();
                    holdSweeper.sweepExpired();
                    return null;
                });
                java.util.concurrent.Future<?> settle = pool.submit(() -> {
                    start.await();
                    walletService.settle(userId, requestId, Micros.of(250));
                    return null;
                });
                start.countDown();
                sweep.get(15, TimeUnit.SECONDS);
                settle.get(15, TimeUnit.SECONDS);
                String status = holdMapper.selectByRequestId(requestId).getStatus();
                assertThat(status).isIn("SETTLED", "EXPIRED");
                long balance = walletMapper
                        .selectByUserId(userId)
                        .getSubBalanceMicros()
                        .amount();
                assertThat(balance).isEqualTo("SETTLED".equals(status) ? 750L : 1_000L);
                assertBalancedAndReconciled(userId);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private void insertHeldRequestRow(String requestId, long userId, long holdMicros) {
        jdbc.update(
                "INSERT INTO chat_requests (request_id, user_id, model, stream, status, settle_status, "
                        + "hold_micros, created_at) VALUES (?, ?, 'it-model', 1, 'STREAMING', 'HELD', ?, NOW(3))",
                requestId,
                userId,
                holdMicros);
    }

    private void assertConsumptionEntries(String requestId, int expectedCount) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries WHERE request_id = ? AND entry_type = 'CONSUMPTION'",
                Integer.class,
                requestId);
        assertThat(count).isEqualTo(expectedCount);
    }

    private void assertBalancedAndReconciled(long userId) {
        List<Long> groupSums = jdbc.queryForList(
                "SELECT SUM(amount_micros) FROM ledger_entries WHERE entry_group IN ("
                        + "SELECT e.entry_group FROM ledger_entries e JOIN ledger_accounts a ON e.account_id = a.id "
                        + "WHERE a.user_id = ?) GROUP BY entry_group",
                Long.class,
                userId);
        assertThat(groupSums).allMatch(sum -> sum != null && sum == 0L);
        WalletRow wallet = walletMapper.selectByUserId(userId);
        assertThat(wallet.getSubHeldMicros().amount())
                .isLessThanOrEqualTo(wallet.getSubBalanceMicros().amount());
        assertThat(wallet.getPackHeldMicros().amount())
                .isLessThanOrEqualTo(wallet.getPackBalanceMicros().amount());
        assertThat(wallet.getSubBalanceMicros().amount()).isEqualTo(accountSum(userId, "USER_SUBSCRIPTION"));
        assertThat(wallet.getPackBalanceMicros().amount()).isEqualTo(accountSum(userId, "USER_PACK"));
    }

    private long accountSum(long userId, String accountType) {
        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM ledger_accounts WHERE account_type = ? AND user_key = ?",
                Long.class,
                accountType,
                userId);
        if (ids.isEmpty()) {
            return 0L;
        }
        long sum = ledgerMapper.sumByAccountId(ids.get(0));
        assertThat(sum).isGreaterThanOrEqualTo(0L);
        return sum;
    }
}
