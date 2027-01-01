package com.bookfriend.gateway.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bookfriend.gateway.auth.mapper.UserMapper;
import com.bookfriend.gateway.auth.model.UserRow;
import com.bookfriend.gateway.billing.mapper.CreditPackMapper;
import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.CreditPackRow;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.billing.model.SubscriptionRow;
import com.bookfriend.gateway.billing.service.EntitlementService;
import com.bookfriend.gateway.billing.service.SubscriptionRenewalService;
import com.bookfriend.gateway.billing.service.SubscriptionService;
import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.gateway.admission.AdmissionGate;
import com.bookfriend.gateway.support.DbCleanup;
import com.bookfriend.gateway.wallet.mapper.WalletMapper;
import com.bookfriend.gateway.wallet.model.WalletRow;
import com.bookfriend.gateway.wallet.service.WalletService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** M3 billing: plans, subscriptions, period rollover, credit packs, plan-based limits/whitelist. */
@Tag("integration")
@SpringBootTest
@ActiveProfiles("test")
class BillingIntegrationTest {

    @Autowired
    SubscriptionService subscriptionService;

    @Autowired
    SubscriptionRenewalService renewalService;

    @Autowired
    EntitlementService entitlementService;

    @Autowired
    AdmissionGate admissionGate;

    @Autowired
    PlanMapper planMapper;

    @Autowired
    CreditPackMapper creditPackMapper;

    @Autowired
    SubscriptionMapper subscriptionMapper;

    @Autowired
    UserMapper userMapper;

    @Autowired
    WalletMapper walletMapper;

    @Autowired
    WalletService walletService;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    StringRedisTemplate redis;

    private final List<Long> users = new ArrayList<>();
    private final List<String> planCodes = new ArrayList<>();
    private final List<String> packCodes = new ArrayList<>();

    @BeforeEach
    void clearRedis() {
        var keys = redis.keys("bf:gw:rl:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    @AfterEach
    void cleanUp() {
        users.forEach(userId -> DbCleanup.deleteUser(jdbc, userId));
        planCodes.forEach(code -> jdbc.update("DELETE FROM plans WHERE code = ?", code));
        packCodes.forEach(code -> jdbc.update("DELETE FROM credit_packs WHERE code = ?", code));
    }

    @Test
    void subscribeGrantsFirstPeriodAndRejectsSecondActiveSubscription() {
        long userId = newUser();
        PlanRow plan = plan(5_000_000L, 30, 5, 60, 100000, null);
        SubscriptionRow subscription = subscriptionService.subscribe(userId, plan.getCode());

        WalletRow wallet = walletMapper.selectByUserId(userId);
        assertThat(wallet.getSubBalanceMicros().amount()).isEqualTo(5_000_000L);
        assertThat(wallet.getSubHeldMicros().amount()).isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE user_id = ? AND source = 'SUBSCRIPTION' "
                                + "AND bucket = 'SUBSCRIPTION' AND amount_micros = 5000000 AND remaining_micros = 5000000",
                        Integer.class,
                        userId))
                .isEqualTo(1);
        String key = jdbc.queryForObject(
                "SELECT idempotency_key FROM credit_grants WHERE user_id = ?", String.class, userId);
        assertThat(key)
                .isEqualTo("sub:" + subscription.getId() + ":"
                        + subscription
                                .getPeriodStart()
                                .truncatedTo(ChronoUnit.SECONDS)
                                .getEpochSecond());
        assertThat(subscription.getPeriodEnd())
                .isEqualTo(subscription.getPeriodStart().plus(30, ChronoUnit.DAYS));
        assertLedgerBalanced(userId);

        assertThatThrownBy(() -> subscriptionService.subscribe(userId, plan.getCode()))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.CONFLICT);
                    assertThat(ex.errorCode().httpStatus().value()).isEqualTo(409);
                });
        assertThat(walletMapper.selectByUserId(userId).getSubBalanceMicros().amount())
                .isEqualTo(5_000_000L);
    }

    @Test
    void dueSubscriptionWithoutAutoRenewEntersGraceThenExpiresAndClearsBalance() {
        long userId = newUser();
        PlanRow plan = plan(5_000_000L, 30, 5, 60, 100000, null);
        SubscriptionRow subscription = subscriptionService.subscribe(userId, plan.getCode());
        String requestId =
                "bfreq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
        walletService.hold(
                userId, requestId, Micros.of(1_500_000), Instant.now().plusSeconds(600));
        walletService.settle(userId, requestId, Micros.of(1_200_000));
        assertThat(walletMapper.selectByUserId(userId).getSubBalanceMicros().amount())
                .isEqualTo(3_800_000L);
        String heldRequestId =
                "bfreq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
        walletService.hold(
                userId, heldRequestId, Micros.of(300_000), Instant.now().plusSeconds(600));
        jdbc.update(
                "UPDATE subscriptions SET period_end = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(5)),
                subscription.getId());

        // Due without a paid renewal or signed agreement: enters grace, balance untouched, no new grant.
        assertThat(renewalService.processDue()).isEqualTo(1);
        SubscriptionRow graced = subscriptionMapper.selectById(subscription.getId());
        assertThat(graced.getStatus()).isEqualTo("ACTIVE");
        assertThat(graced.getGraceUntil()).isNotNull();
        assertThat(graced.getPeriodEnd()).isBefore(Instant.now());
        assertThat(walletMapper.selectByUserId(userId).getSubBalanceMicros().amount())
                .isEqualTo(3_800_000L);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE user_id = ? AND source = 'SUBSCRIPTION'",
                        Integer.class,
                        userId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = 'RENEWAL_FAILED'",
                        Integer.class,
                        userId))
                .isEqualTo(1);
        assertThat(renewalService.processDue()).isZero();

        // Grace over with an active hold: expiry is deferred so in-flight work settles first.
        jdbc.update(
                "UPDATE subscriptions SET grace_until = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(1)),
                subscription.getId());
        assertThat(renewalService.processDue()).isZero();
        assertThat(subscriptionMapper.selectById(subscription.getId()).getStatus())
                .isEqualTo("ACTIVE");
        assertThat(walletMapper.selectByUserId(userId).getSubBalanceMicros().amount())
                .isEqualTo(3_800_000L);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = 'SUBSCRIPTION_EXPIRED'",
                        Integer.class,
                        userId))
                .isZero();

        assertThat(walletService.release(userId, heldRequestId)).isTrue();
        assertThat(renewalService.processDue()).isEqualTo(1);
        assertThat(subscriptionMapper.selectById(subscription.getId()).getStatus())
                .isEqualTo("EXPIRED");
        WalletRow afterExpiry = walletMapper.selectByUserId(userId);
        assertThat(afterExpiry.getSubBalanceMicros().amount()).isZero();
        assertThat(afterExpiry.getSubHeldMicros().amount()).isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = 'SUBSCRIPTION_EXPIRED'",
                        Integer.class,
                        userId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE user_id = ? AND source = 'SUBSCRIPTION'",
                        Integer.class,
                        userId))
                .isEqualTo(1);
        assertThat(renewalService.processDue()).isZero();
        assertLedgerBalanced(userId);
    }

    @Test
    void subscribeWithAgreementRecordsAutoRenewState() {
        long userId = newUser();
        PlanRow plan = plan(5_000_000L, 30, 5, 60, 100000, null);
        SubscriptionRow withAgreement = subscriptionService.subscribe(userId, plan.getCode(), "vpa_test_agreement");
        assertThat(withAgreement.isAutoRenew()).isTrue();
        assertThat(withAgreement.getAutoDebitAgreementNo()).isEqualTo("vpa_test_agreement");
        assertThat(subscriptionMapper.selectById(withAgreement.getId()).getAutoDebitAgreementNo())
                .isEqualTo("vpa_test_agreement");

        long otherUser = newUser();
        SubscriptionRow plain = subscriptionService.subscribe(otherUser, plan.getCode());
        assertThat(plain.isAutoRenew()).isFalse();
        assertThat(plain.getAutoDebitAgreementNo()).isNull();
    }

    @Test
    void packGrantIsIdempotentPerIdempotencyKeyAndCreditsPackBucket() {
        long userId = newUser();
        String packCode = "pack-" + UUID.randomUUID().toString().substring(0, 8);
        packCodes.add(packCode);
        CreditPackRow pack = new CreditPackRow();
        pack.setCode(packCode);
        pack.setName("额度包");
        pack.setPriceCents(1000L);
        pack.setIncludedMicros(2_000_000L);
        pack.setStatus("ACTIVE");
        pack.setCreatedAt(Instant.now());
        creditPackMapper.insert(pack);

        assertThat(subscriptionService.grantPack(userId, packCode, "pay:order-1", 77L))
                .isTrue();
        assertThat(subscriptionService.grantPack(userId, packCode, "pay:order-1", 77L))
                .isFalse();
        WalletRow wallet = walletMapper.selectByUserId(userId);
        assertThat(wallet.getPackBalanceMicros().amount()).isEqualTo(2_000_000L);
        assertThat(wallet.getSubBalanceMicros().amount()).isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE user_id = ? AND source = 'PACK' "
                                + "AND bucket = 'PACK' AND payment_order_id = 77",
                        Integer.class,
                        userId))
                .isEqualTo(1);

        assertThat(subscriptionService.grantPack(userId, packCode, "pay:order-2", 78L))
                .isTrue();
        assertThat(walletMapper.selectByUserId(userId).getPackBalanceMicros().amount())
                .isEqualTo(4_000_000L);
        assertLedgerBalanced(userId);
    }

    @Test
    void planLimitsAndModelWhitelistDriveEntitlementsAndAdmissionGate() {
        long userId = newUser();
        PlanRow plan = plan(9_000_000L, 30, 1, 2, 100000, "[\"allowed-model\"]");
        subscriptionService.subscribe(userId, plan.getCode());

        assertThat(entitlementService.findActivePlan(userId).getCode()).isEqualTo(plan.getCode());
        assertThat(entitlementService.isModelAllowed(userId, "allowed-model")).isTrue();
        assertThat(entitlementService.isModelAllowed(userId, "other-model")).isFalse();

        long noPlanUser = newUser();
        assertThat(entitlementService.findActivePlan(noPlanUser)).isNull();
        assertThat(entitlementService.isModelAllowed(noPlanUser, "any-model")).isTrue();

        var first = admissionGate.acquire(userId, 10);
        assertThatThrownBy(() -> admissionGate.acquire(userId, 10)).isInstanceOfSatisfying(ApiException.class, ex -> {
            assertThat(ex.errorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
            assertThat(ex.getMessage()).contains("并发");
        });
        admissionGate.release(first, 10);
        admissionGate.release(admissionGate.acquire(userId, 10), 10);
        assertThatThrownBy(() -> admissionGate.acquire(userId, 10)).isInstanceOfSatisfying(ApiException.class, ex -> {
            assertThat(ex.errorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
            assertThat(ex.getMessage()).contains("频繁");
        });
    }

    private PlanRow plan(
            long includedMicros,
            int periodDays,
            int maxConcurrency,
            int rpmLimit,
            int tpmLimit,
            String allowedModelsJson) {
        String code = "plan-" + UUID.randomUUID().toString().substring(0, 8);
        planCodes.add(code);
        PlanRow plan = new PlanRow();
        plan.setCode(code);
        plan.setName("测试套餐");
        plan.setPriceCents(1990L);
        plan.setPeriodDays(periodDays);
        plan.setIncludedMicros(includedMicros);
        plan.setMaxConcurrency(maxConcurrency);
        plan.setRpmLimit(rpmLimit);
        plan.setTpmLimit(tpmLimit);
        plan.setAllowedModelsJson(allowedModelsJson);
        plan.setStatus("ACTIVE");
        plan.setCreatedAt(Instant.now());
        planMapper.insert(plan);
        return plan;
    }

    private long newUser() {
        UserRow user = new UserRow();
        user.setEmail("billing-" + UUID.randomUUID() + "@it.example.test");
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

    private void assertLedgerBalanced(long userId) {
        List<Long> sums = jdbc.queryForList(
                "SELECT SUM(amount_micros) FROM ledger_entries WHERE entry_group IN ("
                        + "SELECT e.entry_group FROM ledger_entries e JOIN ledger_accounts a ON e.account_id = a.id "
                        + "WHERE a.user_id = ?) GROUP BY entry_group",
                Long.class,
                userId);
        assertThat(sums).allMatch(sum -> sum != null && sum == 0L);
        Long subAccountSum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(e.amount_micros), 0) FROM ledger_entries e "
                        + "JOIN ledger_accounts a ON e.account_id = a.id "
                        + "WHERE a.user_id = ? AND a.account_type = 'USER_SUBSCRIPTION'",
                Long.class,
                userId);
        Long packAccountSum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(e.amount_micros), 0) FROM ledger_entries e "
                        + "JOIN ledger_accounts a ON e.account_id = a.id "
                        + "WHERE a.user_id = ? AND a.account_type = 'USER_PACK'",
                Long.class,
                userId);
        WalletRow wallet = walletMapper.selectByUserId(userId);
        assertThat(wallet.getSubBalanceMicros().amount()).isEqualTo(subAccountSum);
        assertThat(wallet.getPackBalanceMicros().amount()).isEqualTo(packAccountSum);
    }
}
