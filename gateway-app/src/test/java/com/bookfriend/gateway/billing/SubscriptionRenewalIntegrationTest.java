package com.bookfriend.gateway.billing;

import static com.bookfriend.gateway.support.WebTestSupport.delete;
import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.patchJson;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.billing.service.SubscriptionRenewalService;
import com.bookfriend.gateway.billing.service.SubscriptionService;
import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.payment.channel.VirtualPaySigner;
import com.bookfriend.gateway.payment.service.PaymentMaintenanceService;
import com.bookfriend.gateway.support.DbCleanup;
import com.bookfriend.gateway.support.StubVirtualPay;
import com.bookfriend.gateway.wallet.service.WalletService;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import java.security.PrivateKey;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/** Subscription renewal closure: signed cashier agreement, paid auto-debit renewal, retries/grace/expiry. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class SubscriptionRenewalIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";
    private static final String MERCHANT_PUBLIC_KEY =
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEArpu/XVW69Y2IrckQR/KqryMO8T0mvGl3dzGaqbIYyvD7BjE6w1RQtgYpoCFW6sJrK0j/j4g1N2pylXbels410OigXS7v9PTtDrv4verRACMIqDmkQtltYPV2TJUTGsgko/if/2Ink6sKPQ8KNjmcopNvsRiLSR148GXMigpCATz6Gt6XDmCXwERo2D05Ax8LgsHy38etwPtPgEkJsQabilMgyGzWv4WFm4Y8CwsCoARsyA6NwNk2Md1GlUbAUOCXIwYxHW3jA0MidtXleHkpTCHjWaNSP2cindDHRZvjMUFoLV6cr+0FjLFM6KZLINCbmN71tQ7zzJ5O9g7wXNxLzwIDAQAB";
    private static final long PLAN_PRICE_FEN = 1990L;
    private static final long PLAN_INCLUDED_MICROS = 3_000_000L;

    private static final StubVirtualPay STUB = createStub();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    PlanMapper planMapper;

    @Autowired
    WalletService walletService;

    @Autowired
    SubscriptionRenewalService renewalService;

    @Autowired
    SubscriptionService subscriptionService;

    @Autowired
    PaymentMaintenanceService maintenanceService;

    @Autowired
    TransactionTemplate transactionTemplate;

    @Value("${bf.gateway.payment.test-only.platform-private-key}")
    String platformPrivateKeyBase64;

    private PrivateKey platformPrivateKey;
    private final List<String> planCodes = new ArrayList<>();
    private final List<Long> userIds = new ArrayList<>();

    private static StubVirtualPay createStub() {
        try {
            java.security.PublicKey key = VirtualPaySigner.parsePublicKey(MERCHANT_PUBLIC_KEY);
            return new StubVirtualPay(key);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void paymentProperties(DynamicPropertyRegistry registry) {
        registry.add("bf.gateway.payment.virtualpay.base-url", STUB::baseUrl);
    }

    @AfterAll
    static void closeStub() {
        STUB.close();
    }

    @BeforeEach
    void setUp() {
        platformPrivateKey = VirtualPaySigner.parsePrivateKey(platformPrivateKeyBase64);
        jdbc.update("DELETE FROM payment_callbacks");
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM idempotency_keys");
        jdbc.update("DELETE FROM reconciliation_items WHERE kind = 'PAYMENT'");
        jdbc.update("DELETE FROM reconciliation_runs WHERE kind = 'PAYMENT'");
        jdbc.update("DELETE FROM refund_orders");
        jdbc.update("DELETE FROM payment_orders");
        var keys = redis.keys("bf:gw:wh:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
        STUB.reset();
    }

    @AfterEach
    void cleanUp() {
        for (Long userId : userIds) {
            jdbc.update("DELETE FROM payment_orders WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM audit_logs WHERE target_id = ?", Long.toString(userId));
            DbCleanup.deleteUser(jdbc, userId);
        }
        planCodes.forEach(code -> jdbc.update("DELETE FROM plans WHERE code = ?", code));
    }

    @Test
    void buyingPlanWithSignedAgreementBindsAutoRenewAndCancelRevokesAgreement() throws Exception {
        Session reader = register("renew-buy");
        String planCode = createPlan();
        String agreementNo = "vpa_it_" + unique();
        buyPlan(reader, planCode, agreementNo);

        Map<String, Object> sub = subscriptionRow(reader.userId());
        assertThat(sub.get("auto_renew")).isEqualTo(Boolean.TRUE);
        assertThat(sub.get("auto_debit_agreement_no")).isEqualTo(agreementNo);
        assertThat(sub.get("status")).isEqualTo("ACTIVE");

        HttpResponse<String> view = get(port, "/api/me/subscription", reader.accessToken(), null);
        assertThat(view.statusCode()).isEqualTo(200);
        JsonNode body = json(view.body());
        assertThat(body.get("active").asBoolean()).isTrue();
        assertThat(body.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(body.get("planCode").asText()).isEqualTo(planCode);
        assertThat(body.get("autoRenew").asBoolean()).isTrue();
        assertThat(body.get("agreementSigned").asBoolean()).isTrue();
        assertThat(body.get("nextChargeAt").isNull()).isFalse();
        assertThat(body.get("priceCents").asLong()).isEqualTo(PLAN_PRICE_FEN);
        assertThat(body.get("includedMicros").asLong()).isEqualTo(PLAN_INCLUDED_MICROS);
        assertThat(body.get("periodUsedMicros").asLong()).isZero();
        assertThat(body.get("periodRemainingMicros").asLong()).isEqualTo(PLAN_INCLUDED_MICROS);
        assertThat(body.get("resetsAt").isNull()).isFalse();
        assertThat(body.get("allowedModels").isNull()).isTrue();
        assertThat(body.get("renewalFailures").asInt()).isZero();

        HttpResponse<String> cancel = postJson(port, "/api/me/subscription/cancel-renewal", reader.accessToken(), "{}");
        assertThat(cancel.statusCode()).isEqualTo(200);
        JsonNode cancelled = json(cancel.body());
        assertThat(cancelled.get("autoRenew").asBoolean()).isFalse();
        assertThat(cancelled.get("agreementSigned").asBoolean()).isFalse();
        assertThat(cancelled.get("nextChargeAt").isNull()).isTrue();
        Map<String, Object> afterCancel = subscriptionRow(reader.userId());
        assertThat(afterCancel.get("auto_renew")).isEqualTo(Boolean.FALSE);
        assertThat(afterCancel.get("auto_debit_agreement_no")).isNull();
        assertThat(STUB.agreementStatus(agreementNo)).isEqualTo("CANCELLED");

        HttpResponse<String> secondCancel =
                postJson(port, "/api/me/subscription/cancel-renewal", reader.accessToken(), "{}");
        assertThat(secondCancel.statusCode()).isEqualTo(409);
        assertThat(json(secondCancel.body()).get("error").get("code").asText()).isEqualTo("CONFLICT");
    }

    @Test
    void autoDebitRenewalChargesOnceClearsRemainderExtendsPeriodAndIgnoresDuplicateCallback() throws Exception {
        Session reader = register("renew-debit");
        String planCode = createPlan();
        String agreementNo = "vpa_it_" + unique();
        buyPlan(reader, planCode, agreementNo);
        consume(reader, 500_000L);
        assertThat(subBalance(reader.userId())).isEqualTo(PLAN_INCLUDED_MICROS - 500_000L);
        setPeriodEnd(reader.userId(), Instant.now().minusSeconds(30));

        assertThat(renewalService.processDue()).isEqualTo(1);
        Map<String, Object> renewed = subscriptionRow(reader.userId());
        assertThat(renewed.get("status")).isEqualTo("ACTIVE");
        assertThat(renewed.get("auto_renew")).isEqualTo(Boolean.TRUE);
        assertThat(renewed.get("auto_debit_agreement_no")).isEqualTo(agreementNo);
        assertThat(renewed.get("grace_until")).isNull();
        assertThat(((Number) renewed.get("renewal_failures")).intValue()).isZero();
        Instant newPeriodEnd = instant(renewed, "period_end");
        assertThat(newPeriodEnd).isAfter(Instant.now().plus(29, ChronoUnit.DAYS));
        assertThat(instant(renewed, "period_start")).isAfter(Instant.now().minusSeconds(10));

        List<Map<String, Object>> renewalOrders = jdbc.queryForList(
                "SELECT order_no, purpose, status, amount_fen, included_micros FROM payment_orders "
                        + "WHERE user_id = ? AND purpose = 'RENEWAL'",
                reader.userId());
        assertThat(renewalOrders).hasSize(1);
        Map<String, Object> order = renewalOrders.get(0);
        String renewalOrderNo = (String) order.get("order_no");
        assertThat(order.get("status")).isEqualTo("PAID");
        assertThat(((Number) order.get("amount_fen")).longValue()).isEqualTo(PLAN_PRICE_FEN);
        assertThat(((Number) order.get("included_micros")).longValue()).isEqualTo(PLAN_INCLUDED_MICROS);

        List<StubVirtualPay.CapturedRequest> debits = STUB.requestsTo("/vp/v1/agreements/debit");
        assertThat(debits).hasSize(1);
        assertThat(debits.get(0).body()).contains(agreementNo).contains(renewalOrderNo);

        // Old unheld remainder expired, fresh period grant booked, ledger stays balanced.
        assertThat(subBalance(reader.userId())).isEqualTo(PLAN_INCLUDED_MICROS);
        assertThat(jdbc.queryForObject(
                        "SELECT COALESCE(SUM(e.amount_micros), 0) FROM ledger_entries e "
                                + "JOIN ledger_accounts a ON a.id = e.account_id WHERE a.user_id = ? "
                                + "AND a.account_type = 'USER_SUBSCRIPTION' AND e.entry_type = 'EXPIRE'",
                        Long.class,
                        reader.userId()))
                .isEqualTo(-(PLAN_INCLUDED_MICROS - 500_000L));
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE user_id = ? AND source = 'SUBSCRIPTION'",
                        Integer.class,
                        reader.userId()))
                .isEqualTo(2);
        assertThat(ledgerGroupsBalanced(reader.userId())).isTrue();

        // Idempotent: second run, a duplicate callback and a third run never charge or advance again.
        assertThat(renewalService.processDue()).isZero();
        HttpResponse<String> duplicate = STUB.fireTradePaidCallback(port, renewalOrderNo, platformPrivateKey);
        assertThat(duplicate.statusCode()).isEqualTo(200);
        assertThat(renewalService.processDue()).isZero();
        assertThat(instant(subscriptionRow(reader.userId()), "period_end")).isEqualTo(newPeriodEnd);
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(1);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM payment_orders WHERE user_id = ? AND purpose = 'RENEWAL'",
                        Integer.class,
                        reader.userId()))
                .isEqualTo(1);
        assertThat(subBalance(reader.userId())).isEqualTo(PLAN_INCLUDED_MICROS);
        assertThat(ledgerGroupsBalanced(reader.userId())).isTrue();
    }

    @Test
    void failedDebitRetriesByGapFromLastAttemptThenExpiresAfterGraceAndClosesUndebitedOrder() throws Exception {
        Session reader = register("renew-fail");
        String planCode = createPlan();
        String agreementNo = "vpa_it_" + unique();
        buyPlan(reader, planCode, agreementNo);
        setPeriodEnd(reader.userId(), Instant.now().minusSeconds(30));
        STUB.failNextDebit(3);

        // Attempt 1 right after the period ends fails; the next one waits 6h from this failure.
        assertThat(renewalService.processDue()).isZero();
        Map<String, Object> afterFirst = subscriptionRow(reader.userId());
        assertThat(((Number) afterFirst.get("renewal_failures")).intValue()).isEqualTo(1);
        assertThat(afterFirst.get("grace_until")).isNotNull();
        assertThat(afterFirst.get("renewal_last_attempt_at")).isNotNull();
        assertThat(afterFirst.get("status")).isEqualTo("ACTIVE");
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(1);
        assertThat(notificationCount(reader.userId(), "RENEWAL_FAILED")).isEqualTo(1);
        List<Map<String, Object>> orders = jdbc.queryForList(
                "SELECT order_no, status FROM payment_orders WHERE user_id = ? AND purpose = 'RENEWAL'",
                reader.userId());
        assertThat(orders).hasSize(1);
        String renewalOrderNo = (String) orders.get(0).get("order_no");
        assertThat(orders.get(0).get("status")).isEqualTo("CREATED");

        // Immediate rerun must not consume the second attempt early.
        assertThat(renewalService.processDue()).isZero();
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(1);
        assertThat(((Number) subscriptionRow(reader.userId()).get("renewal_failures")).intValue())
                .isEqualTo(1);

        // 6h after the first failure: attempt 2 fails; the next one waits 24h.
        backdateLastAttempt(reader.userId(), Instant.now().minus(7, ChronoUnit.HOURS));
        assertThat(renewalService.processDue()).isZero();
        Map<String, Object> afterSecond = subscriptionRow(reader.userId());
        assertThat(((Number) afterSecond.get("renewal_failures")).intValue()).isEqualTo(2);
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(2);
        assertThat(notificationCount(reader.userId(), "RENEWAL_FAILED")).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM payment_orders WHERE user_id = ? AND purpose = 'RENEWAL'",
                        Integer.class,
                        reader.userId()))
                .isEqualTo(1);
        assertThat(subBalance(reader.userId())).isEqualTo(PLAN_INCLUDED_MICROS);

        // Immediate rerun after failure 2 is still inside the 24h gap: no third debit request.
        assertThat(renewalService.processDue()).isZero();
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(2);
        assertThat(((Number) subscriptionRow(reader.userId()).get("renewal_failures")).intValue())
                .isEqualTo(2);

        // 24h after the second failure: attempt 3 fails and the schedule is then exhausted.
        backdateLastAttempt(reader.userId(), Instant.now().minus(25, ChronoUnit.HOURS));
        assertThat(renewalService.processDue()).isZero();
        assertThat(((Number) subscriptionRow(reader.userId()).get("renewal_failures")).intValue())
                .isEqualTo(3);
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(3);
        assertThat(notificationCount(reader.userId(), "RENEWAL_FAILED")).isEqualTo(3);
        backdateLastAttempt(reader.userId(), Instant.now().minus(48, ChronoUnit.HOURS));
        assertThat(renewalService.processDue()).isZero();
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(3);
        assertThat(((Number) subscriptionRow(reader.userId()).get("renewal_failures")).intValue())
                .isEqualTo(3);
        assertThat(subBalance(reader.userId())).isEqualTo(PLAN_INCLUDED_MICROS);

        // Grace window ends: expire, clear remainder, close the never-debited order, notify.
        jdbc.update(
                "UPDATE subscriptions SET grace_until = ? WHERE user_id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)),
                reader.userId());
        assertThat(renewalService.processDue()).isEqualTo(1);
        assertThat(subscriptionRow(reader.userId()).get("status")).isEqualTo("EXPIRED");
        assertThat(subBalance(reader.userId())).isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM payment_orders WHERE order_no = ?", String.class, renewalOrderNo))
                .isEqualTo("CLOSED");
        assertThat(notificationCount(reader.userId(), "SUBSCRIPTION_EXPIRED")).isEqualTo(1);
        assertThat(ledgerGroupsBalanced(reader.userId())).isTrue();
        assertThat(renewalService.processDue()).isZero();
    }

    @Test
    void restartedInstanceDoesNotBurnRetryScheduleBackToBack() throws Exception {
        Session reader = register("renew-downtime");
        String planCode = createPlan();
        buyPlan(reader, planCode, "vpa_it_" + unique());
        // Instance was down when the period ended 30h ago: only the first attempt has run so far.
        setPeriodEnd(reader.userId(), Instant.now().minus(30, ChronoUnit.HOURS));
        STUB.failNextDebit(3);

        assertThat(renewalService.processDue()).isZero();
        assertThat(((Number) subscriptionRow(reader.userId()).get("renewal_failures")).intValue())
                .isEqualTo(1);
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(1);

        // The next job run waits its 6h gap instead of immediately firing retries 2 and 3.
        assertThat(renewalService.processDue()).isZero();
        assertThat(((Number) subscriptionRow(reader.userId()).get("renewal_failures")).intValue())
                .isEqualTo(1);
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(1);
    }

    @Test
    void queryRepairOfSignedFirstPurchaseKeepsAgreementAndAutoRenew() throws Exception {
        Session reader = register("renew-repair-sign");
        String planCode = createPlan();
        String agreementNo = "vpa_it_" + unique();
        HttpResponse<String> created = postJson(
                port,
                "/api/payment/orders",
                reader.accessToken(),
                "{\"productCode\":\"" + planCode + "\"}",
                Map.of("Idempotency-Key", "k-" + unique()));
        assertThat(created.statusCode()).isEqualTo(201);
        String orderNo = json(created.body()).get("orderNo").asText();
        STUB.attachAgreementToTrade(orderNo, agreementNo);
        STUB.markPaid(orderNo);
        ageOrder(orderNo, 600);

        // Callback was lost: the query repair path must recover the signed auto-renew as well.
        assertThat(maintenanceService.queryPaying()).isEqualTo(1);
        Map<String, Object> sub = subscriptionRow(reader.userId());
        assertThat(sub.get("status")).isEqualTo("ACTIVE");
        assertThat(sub.get("auto_renew")).isEqualTo(Boolean.TRUE);
        assertThat(sub.get("auto_debit_agreement_no")).isEqualTo(agreementNo);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("PAID");
        assertThat(subBalance(reader.userId())).isEqualTo(PLAN_INCLUDED_MICROS);
    }

    @Test
    void interruptedAutoDebitFulfillmentLeavesPayingOrderRepairedWithoutSecondCharge() throws Exception {
        Session reader = register("renew-interrupted");
        String planCode = createPlan();
        buyPlan(reader, planCode, "vpa_it_" + unique());
        consume(reader, 200_000L);
        setPeriodEnd(reader.userId(), Instant.now().minusSeconds(30));
        // Simulate the grant table being unavailable inside fulfilment after the channel debited.
        jdbc.execute("RENAME TABLE credit_grants TO credit_grants_fulfill_fault");
        try {
            assertThat(renewalService.processDue()).isZero();
        } finally {
            jdbc.execute("RENAME TABLE credit_grants_fulfill_fault TO credit_grants");
        }

        // Debit succeeded at the channel; the order is persisted as PAYING, not left CREATED.
        List<Map<String, Object>> orders = jdbc.queryForList(
                "SELECT order_no, status, channel_trade_no FROM payment_orders "
                        + "WHERE user_id = ? AND purpose = 'RENEWAL'",
                reader.userId());
        assertThat(orders).hasSize(1);
        String renewalOrderNo = (String) orders.get(0).get("order_no");
        assertThat(orders.get(0).get("status")).isEqualTo("PAYING");
        assertThat((String) orders.get(0).get("channel_trade_no")).startsWith("vpt_");
        assertThat(instant(subscriptionRow(reader.userId()), "period_end")).isBefore(Instant.now());
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE user_id = ? AND source = 'SUBSCRIPTION'",
                        Integer.class,
                        reader.userId()))
                .isEqualTo(1);
        assertThat(subBalance(reader.userId())).isEqualTo(PLAN_INCLUDED_MICROS - 200_000L);

        // The payment repair job settles the PAYING order by query: renewed without a second debit.
        ageOrder(renewalOrderNo, 600);
        assertThat(maintenanceService.queryPaying()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM payment_orders WHERE order_no = ?", String.class, renewalOrderNo))
                .isEqualTo("PAID");
        Map<String, Object> renewed = subscriptionRow(reader.userId());
        assertThat(renewed.get("status")).isEqualTo("ACTIVE");
        assertThat(instant(renewed, "period_end")).isAfter(Instant.now().plus(29, ChronoUnit.DAYS));
        assertThat(subBalance(reader.userId())).isEqualTo(PLAN_INCLUDED_MICROS);
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(1);
        assertThat(ledgerGroupsBalanced(reader.userId())).isTrue();
    }

    @Test
    void payingManualRenewalOrderSurvivesGraceExpiryAndIsRestoredByRepair() throws Exception {
        Session reader = register("renew-paying-expire");
        String planCode = createPlan();
        buyPlan(reader, planCode, null);
        consume(reader, 400_000L);
        setPeriodEnd(reader.userId(), Instant.now().minusSeconds(60));
        assertThat(renewalService.processDue()).isEqualTo(1);

        HttpResponse<String> renew = postJson(port, "/api/me/subscription/renew", reader.accessToken(), "{}");
        assertThat(renew.statusCode()).isEqualTo(201);
        String orderNo = json(renew.body()).get("orderNo").asText();
        // Reader paid at the cashier, but the callback was lost, and grace then runs out.
        STUB.markPaid(orderNo);
        jdbc.update(
                "UPDATE subscriptions SET grace_until = ? WHERE user_id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)),
                reader.userId());
        assertThat(renewalService.processDue()).isEqualTo(1);

        assertThat(subscriptionRow(reader.userId()).get("status")).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("PAYING");
        assertThat(subBalance(reader.userId())).isZero();

        ageOrder(orderNo, 600);
        assertThat(maintenanceService.queryPaying()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("PAID");
        Map<String, Object> restored = subscriptionRow(reader.userId());
        assertThat(restored.get("status")).isEqualTo("ACTIVE");
        assertThat(instant(restored, "period_end")).isAfter(Instant.now().plus(29, ChronoUnit.DAYS));
        assertThat(subBalance(reader.userId())).isEqualTo(PLAN_INCLUDED_MICROS);
        assertThat(restored.get("auto_renew")).isEqualTo(Boolean.FALSE);
        assertThat(ledgerGroupsBalanced(reader.userId())).isTrue();
    }

    @Test
    void manualRenewalIsRejectedWhileAutoRenewIsSignedAndAllowedAfterCancel() throws Exception {
        Session reader = register("renew-manual-guard");
        String planCode = createPlan();
        buyPlan(reader, planCode, "vpa_it_" + unique());
        setPeriodEnd(reader.userId(), Instant.now().minusSeconds(60));

        HttpResponse<String> blocked = postJson(port, "/api/me/subscription/renew", reader.accessToken(), "{}");
        assertThat(blocked.statusCode()).isEqualTo(409);
        assertThat(json(blocked.body()).get("error").get("message").asText()).contains("自动续费");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM payment_orders WHERE user_id = ? AND purpose = 'RENEWAL'",
                        Integer.class,
                        reader.userId()))
                .isZero();

        HttpResponse<String> cancel = postJson(port, "/api/me/subscription/cancel-renewal", reader.accessToken(), "{}");
        assertThat(cancel.statusCode()).isEqualTo(200);
        HttpResponse<String> allowed = postJson(port, "/api/me/subscription/renew", reader.accessToken(), "{}");
        assertThat(allowed.statusCode()).isEqualTo(201);
        assertThat(json(allowed.body()).get("status").asText()).isEqualTo("PAYING");
    }

    @Test
    void graceWithoutAutoRenewAllowsManualRenewalOrderAndPaymentRestoresPeriod() throws Exception {
        Session reader = register("renew-manual");
        String planCode = createPlan();
        buyPlan(reader, planCode, null);
        Map<String, Object> sub = subscriptionRow(reader.userId());
        assertThat(sub.get("auto_renew")).isEqualTo(Boolean.FALSE);
        assertThat(sub.get("auto_debit_agreement_no")).isNull();
        consume(reader, 400_000L);

        setPeriodEnd(reader.userId(), Instant.now().minusSeconds(60));
        assertThat(renewalService.processDue()).isEqualTo(1);
        Map<String, Object> graced = subscriptionRow(reader.userId());
        assertThat(graced.get("status")).isEqualTo("ACTIVE");
        assertThat(graced.get("grace_until")).isNotNull();
        assertThat(subBalance(reader.userId())).isEqualTo(PLAN_INCLUDED_MICROS - 400_000L);
        assertThat(renewalService.processDue()).isZero();

        HttpResponse<String> renew = postJson(port, "/api/me/subscription/renew", reader.accessToken(), "{}");
        assertThat(renew.statusCode()).isEqualTo(201);
        JsonNode order = json(renew.body());
        String orderNo = order.get("orderNo").asText();
        assertThat(order.get("status").asText()).isEqualTo("PAYING");
        assertThat(order.get("payUrl").asText()).contains("/vp/cashier/");
        assertThat(order.get("amountFen").asLong()).isEqualTo(PLAN_PRICE_FEN);
        assertThat(jdbc.queryForObject("SELECT purpose FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("RENEWAL");

        STUB.markPaid(orderNo);
        HttpResponse<String> callback = STUB.fireTradePaidCallback(port, orderNo, platformPrivateKey);
        assertThat(callback.statusCode()).isEqualTo(200);
        Map<String, Object> renewed = subscriptionRow(reader.userId());
        assertThat(renewed.get("status")).isEqualTo("ACTIVE");
        assertThat(renewed.get("grace_until")).isNull();
        assertThat(instant(renewed, "period_end")).isAfter(Instant.now().plus(29, ChronoUnit.DAYS));
        assertThat(subBalance(reader.userId())).isEqualTo(PLAN_INCLUDED_MICROS);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE user_id = ? AND source = 'SUBSCRIPTION'",
                        Integer.class,
                        reader.userId()))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("PAID");
        assertThat(ledgerGroupsBalanced(reader.userId())).isTrue();
    }

    @Test
    void advanceRenewalBeforeExpiryExtendsFromCurrentEndAndKeepsRemainder() throws Exception {
        Session reader = register("renew-advance");
        String planCode = createPlan();
        buyPlan(reader, planCode, null);
        consume(reader, 400_000L);
        Map<String, Object> before = subscriptionRow(reader.userId());
        Instant originalEnd = instant(before, "period_end");
        long balanceBefore = subBalance(reader.userId());
        assertThat(balanceBefore).isEqualTo(PLAN_INCLUDED_MICROS - 400_000L);

        HttpResponse<String> renew = postJson(port, "/api/me/subscription/renew", reader.accessToken(), "{}");
        assertThat(renew.statusCode()).isEqualTo(201);
        JsonNode order = json(renew.body());
        String orderNo = order.get("orderNo").asText();
        assertThat(order.get("status").asText()).isEqualTo("PAYING");
        assertThat(order.get("payUrl").asText()).contains("/vp/cashier/");
        assertThat(jdbc.queryForObject("SELECT purpose FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo("RENEWAL");

        STUB.markPaid(orderNo);
        HttpResponse<String> callback = STUB.fireTradePaidCallback(port, orderNo, platformPrivateKey);
        assertThat(callback.statusCode()).isEqualTo(200);

        Map<String, Object> renewed = subscriptionRow(reader.userId());
        assertThat(renewed.get("status")).isEqualTo("ACTIVE");
        assertThat(renewed.get("grace_until")).isNull();
        assertThat(ChronoUnit.SECONDS.between(instant(renewed, "period_start"), originalEnd))
                .isBetween(-2L, 2L);
        assertThat(ChronoUnit.SECONDS.between(originalEnd, instant(renewed, "period_end")))
                .isBetween(30L * 86_400L - 2L, 30L * 86_400L + 2L);
        // Current remainder is kept and the next period's included credit is granted on payment.
        assertThat(subBalance(reader.userId())).isEqualTo(balanceBefore + PLAN_INCLUDED_MICROS);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM credit_grants WHERE user_id = ? AND source = 'SUBSCRIPTION'",
                        Integer.class,
                        reader.userId()))
                .isEqualTo(2);
        assertThat(ledgerGroupsBalanced(reader.userId())).isTrue();

        // A second advance renewal targets the new period end (new idempotency key, new order).
        HttpResponse<String> again = postJson(port, "/api/me/subscription/renew", reader.accessToken(), "{}");
        assertThat(again.statusCode()).isEqualTo(201);
        assertThat(json(again.body()).get("orderNo").asText()).isNotEqualTo(orderNo);
    }

    @Test
    void cancelRenewalTakesEffectLocallyWhenChannelDownAndJobReleasesAgreementLater() throws Exception {
        Session reader = register("renew-cancel-pending");
        String planCode = createPlan();
        String agreementNo = "vpa_it_" + unique();
        buyPlan(reader, planCode, agreementNo);

        STUB.failNextCancelAgreement(1);
        HttpResponse<String> cancel = postJson(port, "/api/me/subscription/cancel-renewal", reader.accessToken(), "{}");
        assertThat(cancel.statusCode()).isEqualTo(200);
        JsonNode view = json(cancel.body());
        assertThat(view.get("autoRenew").asBoolean()).isFalse();
        assertThat(view.get("agreementSigned").asBoolean()).isFalse();
        assertThat(view.get("agreementReleasePending").asBoolean()).isTrue();
        assertThat(view.get("nextChargeAt").isNull()).isTrue();
        Map<String, Object> pending = subscriptionRow(reader.userId());
        assertThat(pending.get("auto_renew")).isEqualTo(Boolean.FALSE);
        assertThat(pending.get("auto_debit_agreement_no")).isEqualTo(agreementNo);
        assertThat(pending.get("cancel_requested_at")).isNotNull();
        assertThat(pending.get("agreement_cancelled_at")).isNull();
        assertThat(pending.get("agreement_cancel_attempts")).isEqualTo(1);
        assertThat(STUB.agreementStatus(agreementNo)).isEqualTo("SIGNED");

        // Even though the channel agreement still exists, a due period must not auto-debit. The
        // release is paced by exponential backoff, so the first job run right after the failed
        // attempt is skipped: the agreement stays pending and the subscription enters grace.
        setPeriodEnd(reader.userId(), Instant.now().minusSeconds(30));
        renewalService.processDue();
        Map<String, Object> graced = subscriptionRow(reader.userId());
        assertThat(graced.get("grace_until")).isNotNull();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM payment_orders WHERE user_id = ? AND purpose = 'RENEWAL'",
                        Integer.class,
                        reader.userId()))
                .isZero();
        assertThat(graced.get("agreement_cancelled_at")).isNull();
        assertThat(graced.get("agreement_cancel_attempts")).isEqualTo(1);
        assertThat(STUB.agreementStatus(agreementNo)).isEqualTo("SIGNED");

        // Once the backoff window (5m after the first failure) has elapsed the job retries.
        backdateAgreementCancelAttempt(reader.userId(), Instant.now().minus(6, ChronoUnit.MINUTES));
        renewalService.processDue();
        Map<String, Object> released = subscriptionRow(reader.userId());
        assertThat(released.get("agreement_cancelled_at")).isNotNull();
        assertThat(released.get("auto_debit_agreement_no")).isNull();
        assertThat(STUB.agreementStatus(agreementNo)).isEqualTo("CANCELLED");
        HttpResponse<String> after = get(port, "/api/me/subscription", reader.accessToken(), null);
        assertThat(after.statusCode()).isEqualTo(200);
        assertThat(json(after.body()).get("agreementReleasePending").asBoolean())
                .isFalse();

        // Once everything is released, cancelling again is an explicit conflict.
        HttpResponse<String> again = postJson(port, "/api/me/subscription/cancel-renewal", reader.accessToken(), "{}");
        assertThat(again.statusCode()).isEqualTo(409);
    }

    @Test
    void renewalFulfilledAfterCancelRequestIsExplicitlyNotifiedForOpsRefund() throws Exception {
        Session reader = register("renew-after-cancel");
        String planCode = createPlan();
        String agreementNo = "vpa_it_" + unique();
        buyPlan(reader, planCode, agreementNo);
        Instant originalEnd = instant(subscriptionRow(reader.userId()), "period_end");
        long balanceBefore = subBalance(reader.userId());

        HttpResponse<String> cancel = postJson(port, "/api/me/subscription/cancel-renewal", reader.accessToken(), "{}");
        assertThat(cancel.statusCode()).isEqualTo(200);
        Map<String, Object> cancelled = subscriptionRow(reader.userId());
        assertThat(cancelled.get("auto_renew")).isEqualTo(Boolean.FALSE);
        assertThat(cancelled.get("cancel_requested_at")).isNotNull();

        // A debit started before cancellation settles afterwards: the paid RENEWAL order arrives.
        String orderNo =
                "bfpay_" + UUID.randomUUID().toString().replace("-", "").substring(0, 13);
        Instant now = Instant.now();
        jdbc.update(
                "INSERT INTO payment_orders (order_no, user_id, product_type, purpose, product_code, amount_fen, "
                        + "included_micros, status, channel, expire_at, idempotency_key, created_at, updated_at) "
                        + "VALUES (?, ?, 'PLAN', 'RENEWAL', ?, ?, ?, 'PAID', 'virtualpay', ?, ?, ?, ?)",
                orderNo,
                reader.userId(),
                planCode,
                PLAN_PRICE_FEN,
                PLAN_INCLUDED_MICROS,
                Timestamp.from(now.plusSeconds(60)),
                "renew-after-cancel:" + orderNo,
                // Created before the reader cancelled, as a real auto-debit order would be.
                Timestamp.from(now.minusSeconds(3600)),
                Timestamp.from(now.minusSeconds(3600)));
        Long orderId = jdbc.queryForObject("SELECT id FROM payment_orders WHERE order_no = ?", Long.class, orderNo);

        boolean renewed = subscriptionService.renewByPaidOrder(
                reader.userId(), planCode, PLAN_INCLUDED_MICROS, orderNo, orderId, now.minusSeconds(3600));
        assertThat(renewed).isTrue();
        Map<String, Object> after = subscriptionRow(reader.userId());
        assertThat(ChronoUnit.SECONDS.between(originalEnd, instant(after, "period_end")))
                .isBetween(30L * 86_400L - 2L, 30L * 86_400L + 2L);
        assertThat(subBalance(reader.userId())).isEqualTo(balanceBefore + PLAN_INCLUDED_MICROS);

        // Explicit notice (never silent) naming the order for the ops refund path.
        Integer notices = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = 'RENEWAL_AFTER_CANCEL'",
                Integer.class,
                reader.userId());
        assertThat(notices).isEqualTo(1);
        String body = jdbc.queryForObject(
                "SELECT body FROM notifications WHERE user_id = ? AND kind = 'RENEWAL_AFTER_CANCEL'",
                String.class,
                reader.userId());
        assertThat(body).contains(orderNo).contains("退款");

        // The automatic fallback is an open PAYMENT reconciliation diff carrying the order, so ops
        // can find and refund it without relying on the notice being read.
        Map<String, Object> diff = jdbc.queryForMap(
                "SELECT * FROM reconciliation_items WHERE order_no = ? AND type = 'RENEWAL_AFTER_CANCEL'", orderNo);
        assertThat(diff.get("kind")).isEqualTo("PAYMENT");
        assertThat(diff.get("status")).isEqualTo("OPEN");
        assertThat(((Number) diff.get("diff_micros")).longValue()).isEqualTo(PLAN_PRICE_FEN * 10_000L);
        assertThat(String.valueOf(diff.get("note"))).contains("待按未使用周期退款");

        // Replaying the same paid order stays idempotent and does not duplicate the notice.
        assertThat(subscriptionService.renewByPaidOrder(
                        reader.userId(), planCode, PLAN_INCLUDED_MICROS, orderNo, orderId))
                .isFalse();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = 'RENEWAL_AFTER_CANCEL'",
                        Integer.class,
                        reader.userId()))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM reconciliation_items WHERE order_no = ? AND type = 'RENEWAL_AFTER_CANCEL'",
                        Integer.class,
                        orderNo))
                .isEqualTo(1);
    }

    @Test
    void planChangeIsNextPeriodOnlyAndAppliedByManualAdvanceRenewal() throws Exception {
        Session reader = register("plan-change-manual");
        String planA = createPlan();
        String planB = createPlan("高级套餐", 3990L, 30, 8_000_000L);
        String planC = createPlan("轻量套餐", 990L, 30, 1_000_000L);
        buyPlan(reader, planA, null);
        consume(reader, 500_000L);
        long balanceBefore = subBalance(reader.userId());
        assertThat(balanceBefore).isEqualTo(PLAN_INCLUDED_MICROS - 500_000L);
        Instant originalEnd = instant(subscriptionRow(reader.userId()), "period_end");

        // A. Request the change: current plan and balance stay untouched until the next rollover.
        HttpResponse<String> requested = postJson(
                port, "/api/me/subscription/change-plan", reader.accessToken(), "{\"planCode\":\"" + planB + "\"}");
        assertThat(requested.statusCode()).isEqualTo(200);
        JsonNode pendingView = json(requested.body());
        assertThat(pendingView.get("planCode").asText()).isEqualTo(planA);
        assertThat(pendingView.get("periodRemainingMicros").asLong()).isEqualTo(balanceBefore);
        JsonNode pendingChange = pendingView.get("pendingChange");
        assertThat(pendingChange.get("planCode").asText()).isEqualTo(planB);
        assertThat(pendingChange.get("planName").asText()).isEqualTo("高级套餐");
        assertThat(pendingChange.get("priceCents").asLong()).isEqualTo(3990L);
        assertThat(pendingChange.get("includedMicros").asLong()).isEqualTo(8_000_000L);
        assertThat(pendingChange.get("periodDays").asInt()).isEqualTo(30);
        assertThat(subscriptionRow(reader.userId()).get("plan_id"))
                .isEqualTo(planByCode(planA).getId());

        // Same plan / unknown plan are refused explicitly; the pending change can be withdrawn.
        HttpResponse<String> samePlan = postJson(
                port, "/api/me/subscription/change-plan", reader.accessToken(), "{\"planCode\":\"" + planA + "\"}");
        assertThat(samePlan.statusCode()).isEqualTo(409);
        HttpResponse<String> unknownPlan = postJson(
                port, "/api/me/subscription/change-plan", reader.accessToken(), "{\"planCode\":\"missing-plan\"}");
        assertThat(unknownPlan.statusCode()).isEqualTo(404);
        HttpResponse<String> withdrawn = delete(port, "/api/me/subscription/change-plan", reader.accessToken());
        assertThat(withdrawn.statusCode()).isEqualTo(200);
        assertThat(json(withdrawn.body()).get("pendingChange").isNull()).isTrue();
        HttpResponse<String> withdrawAgain = delete(port, "/api/me/subscription/change-plan", reader.accessToken());
        assertThat(withdrawAgain.statusCode()).isEqualTo(409);
        HttpResponse<String> reRequested = postJson(
                port, "/api/me/subscription/change-plan", reader.accessToken(), "{\"planCode\":\"" + planB + "\"}");
        assertThat(reRequested.statusCode()).isEqualTo(200);

        // B. Manual advance renewal is priced for the target plan and carries its product code.
        HttpResponse<String> renew = postJson(port, "/api/me/subscription/renew", reader.accessToken(), "{}");
        assertThat(renew.statusCode()).isEqualTo(201);
        JsonNode order = json(renew.body());
        String orderNo = order.get("orderNo").asText();
        assertThat(order.get("amountFen").asLong()).isEqualTo(3990L);
        assertThat(order.get("includedMicros").asLong()).isEqualTo(8_000_000L);
        assertThat(jdbc.queryForObject(
                        "SELECT product_code FROM payment_orders WHERE order_no = ?", String.class, orderNo))
                .isEqualTo(planB);
        // C. While the renewal order is unpaid the change cannot be altered (price already fixed).
        HttpResponse<String> blockedChange = postJson(
                port, "/api/me/subscription/change-plan", reader.accessToken(), "{\"planCode\":\"" + planC + "\"}");
        assertThat(blockedChange.statusCode()).isEqualTo(409);
        assertThat(json(blockedChange.body()).get("error").get("message").asText())
                .contains("未完成的续费订单");
        assertThat(delete(port, "/api/me/subscription/change-plan", reader.accessToken())
                        .statusCode())
                .isEqualTo(409);

        STUB.markPaid(orderNo);
        assertThat(STUB.fireTradePaidCallback(port, orderNo, platformPrivateKey).statusCode())
                .isEqualTo(200);

        // D. The paid renewal retires the old period and starts the next one on the target plan:
        // current remainder is kept, the target plan's included credit is granted (no proration).
        Map<String, Object> after = subscriptionRow(reader.userId());
        assertThat(after.get("plan_id")).isEqualTo(planByCode(planB).getId());
        assertThat(after.get("pending_plan_id")).isNull();
        assertThat(after.get("pending_plan_requested_at")).isNull();
        assertThat(ChronoUnit.SECONDS.between(originalEnd, instant(after, "period_end")))
                .isBetween(30L * 86_400L - 2L, 30L * 86_400L + 2L);
        assertThat(subBalance(reader.userId())).isEqualTo(balanceBefore + 8_000_000L);
        assertThat(ledgerGroupsBalanced(reader.userId())).isTrue();
        JsonNode view = json(
                get(port, "/api/me/subscription", reader.accessToken(), null).body());
        assertThat(view.get("planCode").asText()).isEqualTo(planB);
        assertThat(view.get("priceCents").asLong()).isEqualTo(3990L);
        assertThat(view.get("includedMicros").asLong()).isEqualTo(8_000_000L);
        assertThat(view.get("pendingChange").isNull()).isTrue();
    }

    @Test
    void planChangeIsChargedAndAppliedByAutoDebitAtRenewal() throws Exception {
        Session reader = register("plan-change-auto");
        String planA = createPlan();
        String planB = createPlan("高级套餐", 3990L, 30, 7_000_000L);
        String agreementNo = "vpa_it_" + unique();
        buyPlan(reader, planA, agreementNo);
        consume(reader, 200_000L);
        long balanceBefore = subBalance(reader.userId());
        Instant originalEnd = instant(subscriptionRow(reader.userId()), "period_end");

        HttpResponse<String> requested = postJson(
                port, "/api/me/subscription/change-plan", reader.accessToken(), "{\"planCode\":\"" + planB + "\"}");
        assertThat(requested.statusCode()).isEqualTo(200);
        assertThat(json(requested.body()).get("pendingChange").get("planCode").asText())
                .isEqualTo(planB);

        setPeriodEnd(reader.userId(), Instant.now().minusSeconds(30));
        Instant renewalAt = Instant.now();
        renewalService.processDue();

        Map<String, Object> orderRow = jdbc.queryForMap(
                "SELECT * FROM payment_orders WHERE user_id = ? AND purpose = 'RENEWAL' ORDER BY id DESC LIMIT 1",
                reader.userId());
        assertThat(orderRow.get("status")).isEqualTo("PAID");
        assertThat(((Number) orderRow.get("amount_fen")).longValue()).isEqualTo(3990L);
        assertThat(orderRow.get("product_code")).isEqualTo(planB);

        Map<String, Object> after = subscriptionRow(reader.userId());
        assertThat(after.get("status")).isEqualTo("ACTIVE");
        assertThat(after.get("plan_id")).isEqualTo(planByCode(planB).getId());
        assertThat(after.get("pending_plan_id")).isNull();
        // The ended period rolled over from the renewal moment on the target plan's 30 days.
        assertThat(ChronoUnit.SECONDS.between(renewalAt, instant(after, "period_end")))
                .isBetween(30L * 86_400L - 5L, 30L * 86_400L + 5L);
        assertThat(instant(after, "period_end")).isAfter(originalEnd);
        // The period had ended, so the old remainder was expired and only the target plan's
        // included credit remains (no proration of the unused old-plan balance).
        assertThat(balanceBefore).isEqualTo(PLAN_INCLUDED_MICROS - 200_000L);
        assertThat(subBalance(reader.userId())).isEqualTo(7_000_000L);
        assertThat(ledgerGroupsBalanced(reader.userId())).isTrue();
    }

    @Test
    void opsRenewNowRequiresOpsExtendsSignedSubscriptionAndWritesAudit() throws Exception {
        Session reader = register("renew-ops");
        String planCode = createPlan();
        String agreementNo = "vpa_it_" + unique();
        buyPlan(reader, planCode, agreementNo);
        consume(reader, 100_000L);
        Instant originalEnd = instant(subscriptionRow(reader.userId()), "period_end");
        long balanceBefore = subBalance(reader.userId());

        HttpResponse<String> readerCall =
                postJson(port, "/api/ops/subscriptions/" + reader.userId() + "/renew-now", reader.accessToken(), "{}");
        assertThat(readerCall.statusCode()).isEqualTo(403);

        String opsToken = opsTokenFor(reader);
        HttpResponse<String> opsCall = postJson(
                port,
                "/api/ops/subscriptions/" + reader.userId() + "/renew-now",
                opsToken,
                "{}",
                java.util.Map.of("Idempotency-Key", "rn-ops-key"));
        assertThat(opsCall.statusCode()).isEqualTo(200);
        assertThat(json(opsCall.body()).get("status").asText()).isEqualTo("RENEWED");
        Map<String, Object> renewed = subscriptionRow(reader.userId());
        assertThat(ChronoUnit.SECONDS.between(originalEnd, instant(renewed, "period_end")))
                .isBetween(30L * 86_400L - 2L, 30L * 86_400L + 2L);
        assertThat(Math.abs(ChronoUnit.MILLIS.between(originalEnd, instant(renewed, "period_start"))))
                .isLessThanOrEqualTo(1_000L);
        // Early renewal extends from the current period end and keeps the current remainder.
        assertThat(subBalance(reader.userId())).isEqualTo(balanceBefore + PLAN_INCLUDED_MICROS);
        assertThat(ledgerGroupsBalanced(reader.userId())).isTrue();
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(1);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE action = 'SUBSCRIPTION_RENEW_NOW' AND target_id = ? "
                                + "AND CAST(after_json AS CHAR) LIKE '%SUCCESS%'",
                        Integer.class, Long.toString(reader.userId())))
                .isEqualTo(1);

        // OPS-NEW-2: retrying with the same Idempotency-Key replays instead of debiting again.
        HttpResponse<String> renewReplay = postJson(
                port,
                "/api/ops/subscriptions/" + reader.userId() + "/renew-now",
                opsToken,
                "{}",
                java.util.Map.of("Idempotency-Key", "rn-ops-key"));
        assertThat(renewReplay.statusCode()).isEqualTo(200);
        assertThat(json(renewReplay.body()).get("status").asText()).isEqualTo("RENEWED");
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(1);

        Session unsigned = register("renew-ops-unsigned");
        buyPlan(unsigned, planCode, null);
        String opsToken2 = opsTokenFor(reader);
        HttpResponse<String> conflict =
                postJson(port, "/api/ops/subscriptions/" + unsigned.userId() + "/renew-now", opsToken2, "{}");
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict.body()).get("error").get("message").asText()).contains("未签约自动续费");
    }

    @Test
    void upcomingReminderIsSentOnceInsideWindow() throws Exception {
        Session reader = register("renew-remind");
        String planCode = createPlan();
        buyPlan(reader, planCode, "vpa_it_" + unique());
        setPeriodEnd(reader.userId(), Instant.now().plus(2, ChronoUnit.DAYS));

        assertThat(renewalService.sendUpcomingReminders()).isEqualTo(1);
        assertThat(renewalService.sendUpcomingReminders()).isZero();
        assertThat(notificationCount(reader.userId(), "RENEWAL_UPCOMING")).isEqualTo(1);
        String body = jdbc.queryForObject(
                "SELECT body FROM notifications WHERE user_id = ? AND kind = 'RENEWAL_UPCOMING'",
                String.class,
                reader.userId());
        assertThat(body).contains("测试套餐").contains("19.90").contains("自动扣款");
    }

    // ---------- helpers ----------

    @Test
    void activeSubscriberBlocksPlanTermsChangeAndLegacyInactivePlanStillRenews() throws Exception {
        Session reader = register("renew-plan-guard");
        String planCode = createPlan();
        buyPlan(reader, planCode, "vpa_it_" + unique());
        PlanRow plan = planByCode(planCode);
        Session ops = register("renew-plan-ops");
        String opsToken = opsTokenFor(ops);

        // OPS-1: a plan with active subscribers cannot be deactivated or repriced through the ops API.
        HttpResponse<String> deactivate =
                patchJson(port, "/api/ops/plans/" + plan.getId(), opsToken, "{\"status\":\"INACTIVE\"}");
        assertThat(deactivate.statusCode()).isEqualTo(409);
        assertThat(json(deactivate.body()).get("error").get("message").asText()).contains("在售订阅");
        HttpResponse<String> reprice =
                patchJson(port, "/api/ops/plans/" + plan.getId(), opsToken, "{\"priceCents\":2990}");
        assertThat(reprice.statusCode()).isEqualTo(409);
        // Display-name-only edits stay allowed (not a commercial term).
        HttpResponse<String> rename =
                patchJson(port, "/api/ops/plans/" + plan.getId(), opsToken, "{\"name\":\"历史套餐（改名）\"}");
        assertThat(rename.statusCode()).isEqualTo(200);

        // OPS-1 legacy path: a subscription whose plan was deactivated before the guard still renews
        // on the frozen plan definition instead of being EXPIREd.
        jdbc.update("UPDATE plans SET status = 'INACTIVE' WHERE id = ?", plan.getId());
        setPeriodEnd(reader.userId(), Instant.now().minusSeconds(5));
        assertThat(renewalService.processDue()).isEqualTo(1);
        Map<String, Object> renewed = subscriptionRow(reader.userId());
        assertThat(renewed.get("status")).isEqualTo("ACTIVE");
        assertThat(((Number) renewed.get("renewal_failures")).intValue()).isZero();
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT status FROM plans WHERE id = ?", String.class, plan.getId()))
                .isEqualTo("INACTIVE");
    }

    @Test
    void disabledSubscriberIsSkippedByRenewalAndLosesAccess() throws Exception {
        Session reader = register("renew-disabled");
        String planCode = createPlan();
        buyPlan(reader, planCode, "vpa_it_" + unique());
        setPeriodEnd(reader.userId(), Instant.now().minusSeconds(5));
        jdbc.update("UPDATE users SET status = 'DISABLED' WHERE id = ?", reader.userId());

        // OPS-2: the renewal job neither auto-debits nor expires disabled accounts.
        assertThat(renewalService.processDue()).isZero();
        Map<String, Object> sub = subscriptionRow(reader.userId());
        assertThat(sub.get("status")).isEqualTo("ACTIVE");
        assertThat(((Number) sub.get("renewal_failures")).intValue()).isZero();
        assertThat(STUB.requestsTo("/vp/v1/agreements/debit")).isEmpty();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM payment_orders WHERE user_id = ? AND purpose = 'RENEWAL'",
                        Integer.class,
                        reader.userId()))
                .isZero();
        // AUTH-1: the disabled reader's already-issued access token stops working immediately.
        assertThat(get(port, "/api/me/subscription", reader.accessToken(), null).statusCode())
                .isEqualTo(401);
    }

    private Session register(String prefix) throws Exception {
        String email = uniqueEmail(prefix);
        HttpResponse<String> response = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json(response.body());
        long userId = body.get("user").get("id").asLong();
        userIds.add(userId);
        return new Session(userId, body.get("accessToken").asText(), email);
    }

    private String createPlan() {
        return createPlan("测试套餐", PLAN_PRICE_FEN, 30, PLAN_INCLUDED_MICROS);
    }

    private String createPlan(String name, long priceFen, int periodDays, long includedMicros) {
        String code = "tplan-" + unique();
        planCodes.add(code);
        PlanRow plan = new PlanRow();
        plan.setCode(code);
        plan.setName(name);
        plan.setPriceCents(priceFen);
        plan.setPeriodDays(periodDays);
        plan.setIncludedMicros(includedMicros);
        plan.setMaxConcurrency(5);
        plan.setRpmLimit(60);
        plan.setTpmLimit(100000);
        plan.setStatus("ACTIVE");
        plan.setCreatedAt(Instant.now());
        planMapper.insert(plan);
        return code;
    }

    private PlanRow planByCode(String code) {
        return planMapper.selectByCode(code);
    }

    private String buyPlan(Session session, String planCode, String agreementNo) throws Exception {
        HttpResponse<String> response = postJson(
                port,
                "/api/payment/orders",
                session.accessToken(),
                "{\"productCode\":\"" + planCode + "\"}",
                Map.of("Idempotency-Key", "k-" + unique()));
        assertThat(response.statusCode()).isEqualTo(201);
        String orderNo = json(response.body()).get("orderNo").asText();
        if (agreementNo != null) {
            STUB.attachAgreementToTrade(orderNo, agreementNo);
        }
        STUB.markPaid(orderNo);
        HttpResponse<String> callback = STUB.fireTradePaidCallback(port, orderNo, platformPrivateKey);
        assertThat(callback.statusCode()).isEqualTo(200);
        return orderNo;
    }

    private void consume(Session session, long micros) {
        String requestId =
                "bfreq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
        transactionTemplate.executeWithoutResult(status -> {
            walletService.hold(
                    session.userId(),
                    requestId,
                    Micros.of(micros),
                    Instant.now().plusSeconds(600));
            walletService.settle(session.userId(), requestId, Micros.of(micros));
        });
    }

    private void setPeriodEnd(long userId, Instant periodEnd) {
        jdbc.update(
                "UPDATE subscriptions SET period_end = ? WHERE user_id = ? AND status = 'ACTIVE'",
                Timestamp.from(periodEnd),
                userId);
    }

    private void backdateAgreementCancelAttempt(long userId, Instant at) {
        jdbc.update(
                "UPDATE subscriptions SET agreement_cancel_last_attempt_at = ? WHERE user_id = ? AND status = 'ACTIVE'",
                Timestamp.from(at),
                userId);
    }

    private void backdateLastAttempt(long userId, Instant at) {
        jdbc.update(
                "UPDATE subscriptions SET renewal_last_attempt_at = ? WHERE user_id = ? AND status = 'ACTIVE'",
                Timestamp.from(at),
                userId);
    }

    private void ageOrder(String orderNo, int secondsAgo) {
        jdbc.update(
                "UPDATE payment_orders SET created_at = ? WHERE order_no = ?",
                Timestamp.from(Instant.now().minusSeconds(secondsAgo)),
                orderNo);
    }

    private Map<String, Object> subscriptionRow(long userId) {
        return jdbc.queryForMap("SELECT * FROM subscriptions WHERE user_id = ? ORDER BY id DESC LIMIT 1", userId);
    }

    private static Instant instant(Map<String, Object> row, String column) {
        Object value = row.get(column);
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof java.time.LocalDateTime dateTime) {
            return dateTime.toInstant(java.time.ZoneOffset.UTC);
        }
        throw new IllegalStateException("unexpected temporal value: " + value);
    }

    private long subBalance(long userId) {
        Long value =
                jdbc.queryForObject("SELECT sub_balance_micros FROM wallets WHERE user_id = ?", Long.class, userId);
        return value == null ? 0L : value;
    }

    private int notificationCount(long userId, String kind) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = ?", Integer.class, userId, kind);
        return count == null ? 0 : count;
    }

    private boolean ledgerGroupsBalanced(long userId) {
        List<Long> sums = jdbc.queryForList(
                "SELECT SUM(amount_micros) FROM ledger_entries WHERE entry_group IN ("
                        + "SELECT e.entry_group FROM ledger_entries e JOIN ledger_accounts a ON e.account_id = a.id "
                        + "WHERE a.user_id = ?) GROUP BY entry_group",
                Long.class,
                userId);
        return sums.stream().allMatch(sum -> sum != null && sum == 0L);
    }

    private String opsTokenFor(Session session) throws Exception {
        jdbc.update("UPDATE users SET role = 'OPS' WHERE id = ?", session.userId());
        HttpResponse<String> login = postJson(
                port,
                "/api/auth/login",
                null,
                "{\"email\":\"" + session.email() + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(login.statusCode()).isEqualTo(200);
        return json(login.body()).get("accessToken").asText();
    }

    private static String unique() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private record Session(long userId, String accessToken, String email) {}
}
