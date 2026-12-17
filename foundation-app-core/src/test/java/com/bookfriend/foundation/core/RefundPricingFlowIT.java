package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.account.persistence.UserMapper;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.common.audit.AuditMapper;
import com.bookfriend.foundation.common.outbox.OutboxMapper;
import com.bookfriend.foundation.common.outbox.OutboxWriter;
import com.bookfriend.foundation.flashsale.domain.Activity;
import com.bookfriend.foundation.flashsale.service.FlashSaleExceptions;
import com.bookfriend.foundation.flashsale.service.FlashSaleService;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.persistence.RefundMapper;
import com.bookfriend.foundation.payment.service.FulfillmentService;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import com.bookfriend.foundation.payment.service.PaymentService;
import com.bookfriend.foundation.payment.service.RefundService;
import com.bookfriend.foundation.quota.service.QuotaExceptions;
import com.bookfriend.foundation.quota.service.QuotaService;
import com.bookfriend.foundation.wallet.domain.CreditLot;
import com.bookfriend.foundation.wallet.persistence.AccountMapper;
import com.bookfriend.foundation.wallet.persistence.PayLedgerMapper;
import com.bookfriend.foundation.wallet.persistence.TokenLedgerMapper;
import com.bookfriend.foundation.wallet.service.WalletExceptions;
import com.bookfriend.foundation.wallet.service.WalletService;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;





@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class RefundPricingFlowIT {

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
    private org.springframework.test.web.servlet.MockMvc mvc;

    @Autowired
    private UserMapper users;

    @Autowired
    private ProductService products;

    @Autowired
    private OrderService orders;

    @Autowired
    private PaymentService payments;

    @Autowired
    private RefundService refunds;

    @Autowired
    private RefundMapper refundMapper;

    @Autowired
    private FulfillmentService fulfillment;

    @Autowired
    private WalletService wallet;

    @Autowired
    private QuotaService quota;

    @Autowired
    private FlashSaleService flashSales;

    @Autowired
    private OutboxMapper outbox;

    @Autowired
    private OutboxWriter outboxWriter;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private PayLedgerMapper payLedger;

    @Autowired
    private TokenLedgerMapper tokenLedger;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    @Autowired
    private AuditMapper audits;

    @Autowired
    private AccountMapper accountMapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private static final java.util.concurrent.atomic.AtomicLong LOT_SEQ =
            new java.util.concurrent.atomic.AtomicLong(910000);

    @Test
    void settleChargesOverageUpToActualWhenBalanceSufficient() {
        long uid = uid("ov1");
        wallet.issueOrderCredits(uid, LOT_SEQ.incrementAndGet(), 1000, LocalDateTime.now(clock));

        var reservation = quota.reserve(uid, "s-ov1", "m-1", "chat", 0,
                null, null, 1000, 1000);
        assertEquals(3, reservation.reservedCredits());

        var settled = quota.settle(uid,
                usage(reservation.reservationNo(), 10000, 1000, null, null));
        assertEquals("SETTLED", settled.status());
        assertEquals(12, settled.actualCredits());
        assertEquals(0, settled.unbilledCredits());
        assertEquals(988, wallet.account(uid).availableCredits());
        assertEquals(0, wallet.account(uid).frozenCredits());
        assertEquals(12, wallet.lots(uid).get(0).consumedCredits());

        var again = quota.settle(uid,
                usage(reservation.reservationNo(), 10000, 1000, null, null));
        assertEquals("SETTLED", again.status());
        assertEquals(12, again.actualCredits());
        assertEquals(0, again.unbilledCredits());
        assertEquals(988, wallet.account(uid).availableCredits());
        assertEquals(12, wallet.lots(uid).get(0).consumedCredits());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void settleStopsAtZeroBalanceAndRecordsUnbilled() {
        long uid = uid("ov2");
        wallet.issueOrderCredits(uid, LOT_SEQ.incrementAndGet(), 3, LocalDateTime.now(clock));

        var reservation = quota.reserve(uid, "s-ov2", "m-1", "chat", 2);
        assertEquals(2, reservation.reservedCredits());

        var settled = quota.settle(uid,
                usage(reservation.reservationNo(), 30000, 15000, null, null));
        assertEquals(3, settled.actualCredits());
        assertEquals(57, settled.unbilledCredits());
        assertEquals(0, wallet.account(uid).availableCredits());
        assertEquals(0, wallet.account(uid).frozenCredits());
        var record = quota.get(reservation.reservationNo());
        assertEquals(3, record.actualCredits());
        assertEquals(57, record.unbilledCredits());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void pricingUsesModelRuleFallsBackToDefaultAndExcludesFuture() {
        long uid = uid("pr1");
        wallet.issueOrderCredits(uid, LOT_SEQ.incrementAndGet(), 1000, LocalDateTime.now(clock));
        insertRule("mimo", "t-mimo", 10, 0, 0, 0, "2026-01-01 00:00:00");
        insertRule("mimo", "t-future", 50, 0, 0, 0, "2030-01-01 00:00:00");

        var hit = quota.reserve(uid, "s-pr1", "m-1", "chat", 0, "mimo", "t-mimo", 1000, 0);
        assertEquals(10, hit.reservedCredits());
        var settledHit = quota.settle(uid, usage(hit.reservationNo(), 2000, 0, "mimo", "t-mimo"));
        assertEquals(20, settledHit.actualCredits());

        var future = quota.reserve(uid, "s-pr1", "m-2", "chat", 0, "mimo", "t-future", 1000, 0);
        assertEquals(1, future.reservedCredits());
        var settledFuture = quota.settle(uid, usage(future.reservationNo(), 2000, 0, "mimo", "t-future"));
        assertEquals(2, settledFuture.actualCredits());

        var fallback = quota.reserve(uid, "s-pr1", "m-3", "chat", 0, "nope", "nope-model", 2000, 0);
        assertEquals(2, fallback.reservedCredits());
    }

    @Test
    void pricingRulesUseReasoningZeroAndRetireLegacySeeds() {
        LocalDateTime now = LocalDateTime.now(clock);
        String[][] expected = {
                {"mimo", "mimo-v2.6-flash", "1", "2"},
                {"mimo", "mimo-v2.6-pro", "4", "8"},
                {"deepseek", "deepseek-flash", "1", "2"},
                {"deepseek", "deepseek-v4-pro", "4", "8"},
                {"default", "default", "1", "2"}
        };
        for (String[] model : expected) {
            var legacy = jdbc.queryForMap("""
                    SELECT input_credits_per_k, output_credits_per_k, reasoning_credits_per_k,
                           cached_credits_per_k, active
                    FROM qt_pricing_rules
                    WHERE provider = ? AND model = ? AND effective_from = '2026-01-01 00:00:00'
                    """, model[0], model[1]);
            assertEquals(Long.parseLong(model[2]),
                    ((Number) legacy.get("input_credits_per_k")).longValue());
            assertEquals(Long.parseLong(model[3]),
                    ((Number) legacy.get("output_credits_per_k")).longValue());
            assertEquals(Long.parseLong(model[3]),
                    ((Number) legacy.get("reasoning_credits_per_k")).longValue());
            assertEquals(0L, ((Number) legacy.get("cached_credits_per_k")).longValue());
            assertFalse((Boolean) legacy.get("active"));

            var current = jdbc.queryForMap("""
                    SELECT input_credits_per_k, output_credits_per_k, reasoning_credits_per_k,
                           cached_credits_per_k, active
                    FROM qt_pricing_rules
                    WHERE provider = ? AND model = ? AND effective_from = '2026-01-02 00:00:00'
                    """, model[0], model[1]);
            assertEquals(Long.parseLong(model[2]),
                    ((Number) current.get("input_credits_per_k")).longValue());
            assertEquals(Long.parseLong(model[3]),
                    ((Number) current.get("output_credits_per_k")).longValue());
            assertEquals(0L, ((Number) current.get("reasoning_credits_per_k")).longValue());
            assertEquals(0L, ((Number) current.get("cached_credits_per_k")).longValue());
            assertTrue((Boolean) current.get("active"));

            var selected = jdbc.queryForMap("""
                    SELECT input_credits_per_k, output_credits_per_k, reasoning_credits_per_k,
                           cached_credits_per_k,
                           DATE_FORMAT(effective_from, '%Y-%m-%d %H:%i:%s') AS effective_from
                    FROM qt_pricing_rules
                    WHERE active = TRUE AND effective_from <= ?
                      AND provider = ? AND model = ?
                    ORDER BY effective_from DESC, id DESC
                    LIMIT 1
                    """, now, model[0], model[1]);
            assertEquals("2026-01-02 00:00:00", selected.get("effective_from"));
            assertEquals(0L, ((Number) selected.get("reasoning_credits_per_k")).longValue());
        }
    }

    @Test
    void reasoningTokensAreChargedOnceAndEstimatesUseCurrentPricing() {
        long uid = uid("c1r");
        wallet.issueOrderCredits(uid, LOT_SEQ.incrementAndGet(), 10_000, LocalDateTime.now(clock));

        var defaultEstimate = quota.reserve(uid, "s-c1", "m-default", "chat", 0,
                null, null, 1000, 1000);
        assertEquals(3, defaultEstimate.reservedCredits());
        assertEquals(0L, defaultEstimate.reasoningCreditsPerK());
        var defaultCharged = quota.settle(uid,
                usageWithReasoning(defaultEstimate.reservationNo(), 1000, 501, 500, null, null));
        assertEquals(3, defaultCharged.actualCredits());

        var flashEstimate = quota.reserve(uid, "s-c1", "m-flash", "chat", 0,
                "mimo", "mimo-v2.6-flash", 1000, 1000);
        assertEquals(3, flashEstimate.reservedCredits());
        assertEquals(0L, flashEstimate.reasoningCreditsPerK());
        var flashCharged = quota.settle(uid,
                usageWithReasoning(flashEstimate.reservationNo(), 1000, 2000, 1500,
                        "mimo", "mimo-v2.6-flash"));
        assertEquals(5, flashCharged.actualCredits());

        var flashPlainEstimate = quota.reserve(uid, "s-c1", "m-flash-plain", "chat", 0,
                "mimo", "mimo-v2.6-flash", 1000, 1000);
        assertEquals(3, flashPlainEstimate.reservedCredits());
        var flashPlainCharged = quota.settle(uid,
                usage(flashPlainEstimate.reservationNo(), 1000, 2000, "mimo", "mimo-v2.6-flash"));
        assertEquals(5, flashPlainCharged.actualCredits());

        var proEstimate = quota.reserve(uid, "s-c1", "m-pro", "chat", 0,
                "mimo", "mimo-v2.6-pro", 1000, 1000);
        assertEquals(12, proEstimate.reservedCredits());
        var proCharged = quota.settle(uid,
                usageWithReasoning(proEstimate.reservationNo(), 1000, 2000, 1500,
                        "mimo", "mimo-v2.6-pro"));
        assertEquals(20, proCharged.actualCredits());
        var proUsage = jdbc.queryForMap("""
                SELECT pricing_rule_id, input_credits_per_k, output_credits_per_k,
                       reasoning_credits_per_k, cached_credits_per_k, actual_credits
                FROM qt_usages WHERE reservation_no = ?
                """, proEstimate.reservationNo());
        Long currentProRuleId = jdbc.queryForObject("""
                SELECT id FROM qt_pricing_rules
                WHERE provider = 'mimo' AND model = 'mimo-v2.6-pro'
                  AND effective_from = '2026-01-02 00:00:00'
                """, Long.class);
        assertEquals(currentProRuleId, ((Number) proUsage.get("pricing_rule_id")).longValue());
        assertEquals(4L, ((Number) proUsage.get("input_credits_per_k")).longValue());
        assertEquals(8L, ((Number) proUsage.get("output_credits_per_k")).longValue());
        assertEquals(0L, ((Number) proUsage.get("reasoning_credits_per_k")).longValue());
        assertEquals(0L, ((Number) proUsage.get("cached_credits_per_k")).longValue());
        assertEquals(20L, ((Number) proUsage.get("actual_credits")).longValue());

        var deepseekFlashEstimate = quota.reserve(uid, "s-c1", "m-ds-flash", "chat", 0,
                "deepseek", "deepseek-flash", 1000, 1000);
        assertEquals(3, deepseekFlashEstimate.reservedCredits());
        var deepseekFlashCharged = quota.settle(uid,
                usageWithReasoning(deepseekFlashEstimate.reservationNo(), 1000, 2000, 1500,
                        "deepseek", "deepseek-flash"));
        assertEquals(5, deepseekFlashCharged.actualCredits());

        var deepseekProEstimate = quota.reserve(uid, "s-c1", "m-ds-pro", "chat", 0,
                "deepseek", "deepseek-v4-pro", 1000, 1000);
        assertEquals(12, deepseekProEstimate.reservedCredits());
        var deepseekProCharged = quota.settle(uid,
                usageWithReasoning(deepseekProEstimate.reservationNo(), 1000, 2000, 1500,
                        "deepseek", "deepseek-v4-pro"));
        assertEquals(20, deepseekProCharged.actualCredits());

        assertEquals(9942, wallet.account(uid).availableCredits());
        assertEquals(0, wallet.account(uid).frozenCredits());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void reserveEstimatesFromTokensAndClampsToReserveMax() {
        long uid = uid("cl1");
        wallet.issueOrderCredits(uid, LOT_SEQ.incrementAndGet(), 20000, LocalDateTime.now(clock));

        var huge = quota.reserve(uid, "s-cl1", "m-1", "chat", 0,
                null, null, 10_000_000, 10_000_000);
        assertEquals(2000, huge.reservedCredits());
        quota.release(huge.reservationNo());

        var legacy = quota.reserve(uid, "s-cl1", "m-2", "chat", 100);
        assertEquals(100, legacy.reservedCredits());
        quota.release(legacy.reservationNo());

        var fallback = quota.reserve(uid, "s-cl1", "m-3", "chat", 0);
        assertEquals(500, fallback.reservedCredits());
    }

    @Test
    void partialRefundBoundsByUnconsumedCredits() {
        long uid = uid("rf1");
        Product pack = products.create("rp-pack1", "退款包A", 100, 1000);
        Order order = orders.create(uid, pack.id(), 1, "ro-rf1");
        payments.pay(uid, order.id(), "rp-rf1");
        fulfillment.runOnce();
        assertEquals(OrderStatus.FULFILLED, orders.get(order.id()).status());

        assertTrue(wallet.postpaidCharge(uid, "consume-rf1", 30, LocalDateTime.now(clock)));

        var overLimit = assertThrows(PaymentExceptions.RefundNotAllowedException.class,
                () -> refunds.refund(uid, order.id(), 800L, "超额", "rk-rf1a"));
        assertEquals("超过可退上限", overLimit.getMessage());
        assertEquals(0, refundMapper.sumSucceededByPayment(succeededPaymentId(order.id())));

        Refund refund = refunds.refund(uid, order.id(), null, "部分退款", "rk-rf1b");
        assertEquals(700, refund.amountCents());
        assertEquals(RefundStatus.SUCCEEDED, refund.status());
        assertEquals(700, refundMapper.sumSucceededByPayment(succeededPaymentId(order.id())));
        assertEquals(0, wallet.account(uid).availableCredits());

        CreditLot lot = wallet.lotByOrder(order.id());
        assertEquals(0, lot.remaining());
        assertEquals("REFUNDED", lot.status());

        var drained = assertThrows(PaymentExceptions.RefundNotAllowedException.class,
                () -> refunds.refund(uid, order.id(), null, "再次退款", "rk-rf1c"));
        assertEquals("无可退金额", drained.getMessage());
        assertEquals(OrderStatus.FULFILLED, orders.get(order.id()).status());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void paidUnfulfilledOrderRefundsFullAmountWithoutClaw() {
        long uid = uid("rf2");
        Product pack = products.create("rp-pack2", "退款包B", 100, 1000);
        Order order = orders.create(uid, pack.id(), 1, "ro-rf2");
        payments.pay(uid, order.id(), "rp-rf2");

        Refund refund = refunds.refund(uid, order.id(), null, "未履约退款", "rk-rf2a");
        assertEquals(1000, refund.amountCents());
        assertEquals(OrderStatus.REFUNDED, orders.get(order.id()).status());
        assertTrue(wallet.lots(uid).isEmpty());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void partialRefundsKeepStatusUntilFullyRefunded() {
        long uid = uid("rf3");
        Product pack = products.create("rp-pack3", "退款包C", 100, 1000);
        Order order = orders.create(uid, pack.id(), 1, "ro-rf3");
        payments.pay(uid, order.id(), "rp-rf3");

        Refund first = refunds.refund(uid, order.id(), 400L, "先退部分", "rk-rf3a");
        assertEquals(400, first.amountCents());
        assertEquals(OrderStatus.PAID, orders.get(order.id()).status());
        assertEquals(400, paymentRefundedCents(order.id()));

        Refund second = refunds.refund(uid, order.id(), null, "退清", "rk-rf3b");
        assertEquals(600, second.amountCents());
        assertEquals(OrderStatus.REFUNDED, orders.get(order.id()).status());
        assertEquals(1000, paymentRefundedCents(order.id()));
        assertEquals(1000, refundMapper.sumSucceededByPayment(succeededPaymentId(order.id())));
    }

    @Test
    void paidEventOnRefundedOrderIsSkippedAndPublished() {
        long uid = uid("rf4");
        Product pack = products.create("rp-pack4", "退款包D", 100, 1000);
        Order order = orders.create(uid, pack.id(), 1, "ro-rf4");
        payments.pay(uid, order.id(), "rp-rf4");
        fulfillment.runOnce();
        assertEquals(OrderStatus.FULFILLED, orders.get(order.id()).status());
        assertEquals(100, wallet.account(uid).availableCredits());

        Refund refund = refunds.refund(uid, order.id(), null, "退清", "rk-rf4a");
        assertEquals(1000, refund.amountCents());
        assertEquals(OrderStatus.REFUNDED, orders.get(order.id()).status());
        assertEquals(0, wallet.account(uid).availableCredits());

        outboxWriter.append("order", order.id(), "order.paid",
                "{\"orderId\":" + order.id() + "}", LocalDateTime.now(clock));
        double skippedBefore = meterRegistry.counter("fulfillment_skipped_total").count();
        int auditBefore = audits.countByAction("FULFILLMENT_SKIPPED");
        fulfillment.runOnce();
        assertEquals(skippedBefore + 1,
                meterRegistry.counter("fulfillment_skipped_total").count());

        assertEquals(auditBefore + 1, audits.countByAction("FULFILLMENT_SKIPPED"));
        assertTrue(outbox.findDueByType("order.paid", LocalDateTime.now(clock).plusSeconds(1), 100)
                .stream().noneMatch(event -> event.aggregateId() == order.id()));
        assertTrue(wallet.lots(uid).stream().allMatch(lot -> "REFUNDED".equals(lot.status())));
    }

    @Test
    void flashSaleRecordsLimitSnapshotAndValidatesAgainstIt() throws Exception {
        String token = register("fs1");
        long uid = users.findByUsername("fs1").id();
        Product pack = products.create("rp-fs1", "秒杀快照包", 100, 100);
        LocalDateTime now = LocalDateTime.now(clock);
        Activity activity = flashSales.create(pack.id(), "快照活动", 5000, 10, 2,
                now.minusMinutes(1), now.plusHours(1));

        Order first = flashSales.purchase(uid, activity.id(), "fs-1");
        assertEquals(50, first.amountCents());
        assertEquals(50, orders.item(first.id()).unitPriceCents());
        Long snapshot = jdbc.queryForObject(
                "SELECT limit_snapshot FROM fs_user_quotas WHERE activity_id = ? AND user_id = ?",
                Long.class, activity.id(), uid);
        assertEquals(2L, snapshot);

        jdbc.update("UPDATE fs_activities SET per_user_limit = 5 WHERE id = ?", activity.id());
        flashSales.purchase(uid, activity.id(), "fs-2");
        assertThrows(FlashSaleExceptions.LimitReachedException.class,
                () -> flashSales.purchase(uid, activity.id(), "fs-3"));
        assertEquals(2, countUsed(activity.id(), uid));
    }

    private int countUsed(long activityId, long userId) {
        Integer used = jdbc.queryForObject(
                "SELECT used FROM fs_user_quotas WHERE activity_id = ? AND user_id = ?",
                Integer.class, activityId, userId);
        return used == null ? 0 : used;
    }

    private long succeededPaymentId(long orderId) {
        Long paymentId = jdbc.queryForObject(
                "SELECT id FROM pay_payments WHERE order_id = ? AND status = 'SUCCEEDED'",
                Long.class, orderId);
        return paymentId == null ? 0 : paymentId;
    }

    private long paymentRefundedCents(long orderId) {
        Long refunded = jdbc.queryForObject(
                "SELECT refunded_cents FROM pay_payments WHERE order_id = ? AND status = 'SUCCEEDED'",
                Long.class, orderId);
        return refunded == null ? 0 : refunded;
    }

    @Test
    void sameUserConcurrentRefundsOnDifferentOrdersAllSucceedWithoutDeadlock() throws Exception {

        long uid = uid("bb1");
        Product pack = products.create("rp-bb1", "并发多单退款包", 100, 1000);
        int threads = 20;
        long[] orderIds = new long[threads];
        for (int i = 0; i < threads; i++) {
            Order order = orders.create(uid, pack.id(), 1, "ro-bb1-" + i);
            payments.pay(uid, order.id(), "rp-bb1-" + i);
            orderIds[i] = order.id();
        }
        awaitAllFulfilled(orderIds);
        assertEquals(100L * threads, wallet.account(uid).availableCredits());

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Refund>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final long orderId = orderIds[i];
            final String key = "rk-bb1-" + i;
            results.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return refunds.refund(uid, orderId, null, "并发整单退", key);
            }));
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        go.countDown();
        for (Future<Refund> result : results) {
            Refund refund = result.get(30, TimeUnit.SECONDS);
            assertEquals(RefundStatus.SUCCEEDED, refund.status());
            assertEquals(1000, refund.amountCents());
        }
        pool.shutdownNow();

        for (long orderId : orderIds) {
            assertEquals(OrderStatus.REFUNDED, orders.get(orderId).status());
            assertEquals(1000, paymentRefundedCents(orderId));
            CreditLot lot = wallet.lotByOrder(orderId);
            assertNotNull(lot);
            assertEquals(0, lot.remaining());
            assertEquals("REFUNDED", lot.status());
        }
        assertEquals(0, wallet.account(uid).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void fulfillmentAndRefundOnDifferentOrdersOfSameUserDoNotDeadlock() throws Exception {

        long uid = uid("bb2");
        Product pack = products.create("rp-bb2", "履约退款并发包", 100, 1000);
        int rounds = 5;
        for (int round = 0; round < rounds; round++) {
            Order toFulfill = orders.create(uid, pack.id(), 1, "ro-bb2-f-" + round);
            payments.pay(uid, toFulfill.id(), "rp-bb2-f-" + round);
            Order toRefund = orders.create(uid, pack.id(), 1, "ro-bb2-r-" + round);
            payments.pay(uid, toRefund.id(), "rp-bb2-r-" + round);

            outbox.findDueByType("order.paid", LocalDateTime.now(clock).plusSeconds(1), 100)
                    .stream().filter(event -> event.aggregateId() == toRefund.id())
                    .forEach(event -> outbox.markPublished(event.id(), LocalDateTime.now(clock)));

            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Future<Integer> fulfill = pool.submit(() -> {
                ready.countDown();
                go.await();
                return fulfillment.runOnce();
            });
            final long refundOrderId = toRefund.id();
            final String refundKey = "rk-bb2-" + round;
            Future<Refund> refundFuture = pool.submit(() -> {
                ready.countDown();
                go.await();
                return refunds.refund(uid, refundOrderId, null, "并发退款", refundKey);
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            assertTrue(fulfill.get(20, TimeUnit.SECONDS) >= 1);
            Refund refund = refundFuture.get(20, TimeUnit.SECONDS);
            pool.shutdownNow();

            assertEquals(1000, refund.amountCents());
            assertEquals(RefundStatus.SUCCEEDED, refund.status());
            assertEquals(OrderStatus.FULFILLED, orders.get(toFulfill.id()).status());
            assertEquals(OrderStatus.REFUNDED, orders.get(toRefund.id()).status());
            assertEquals(1000, paymentRefundedCents(toRefund.id()));
        }
        assertEquals(100L * rounds, wallet.account(uid).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void concurrentSameKeyRefundAcrossOrdersRejectsSecond() throws Exception {
        long uid = uid("bb3");
        Product pack = products.create("rp-bb3", "same-key", 100, 1000);
        Order firstOrder = orders.create(uid, pack.id(), 1, "ro-bb3-a");
        payments.pay(uid, firstOrder.id(), "rp-bb3-a");
        Order secondOrder = orders.create(uid, pack.id(), 1, "ro-bb3-b");
        payments.pay(uid, secondOrder.id(), "rp-bb3-b");
        awaitAllFulfilled(new long[]{firstOrder.id(), secondOrder.id()});

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Refund>> results = new ArrayList<>();
        long[] orderIds = {firstOrder.id(), secondOrder.id()};
        for (long orderId : orderIds) {
            results.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return refunds.refund(uid, orderId, null, "same-key", "rk-bb3-same");
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        Refund winner = null;
        int rejected = 0;
        for (Future<Refund> future : results) {
            try {
                Refund result = future.get(20, TimeUnit.SECONDS);
                assertTrue(winner == null, "只能有一个订单使用同一幂等键");
                winner = result;
            } catch (java.util.concurrent.ExecutionException failure) {
                assertTrue(failure.getCause() instanceof
                        com.bookfriend.foundation.payment.service.PaymentExceptions.RefundNotAllowedException,
                        String.valueOf(failure.getCause()));
                rejected++;
            }
        }
        pool.shutdownNow();

        assertTrue(winner != null);
        assertEquals(1, rejected);
        assertEquals(1000, winner.amountCents());
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_refunds WHERE user_id = ? AND idempotency_key = ?",
                Long.class, uid, "rk-bb3-same"));
        long refundedOrderId = winner.orderId();
        long untouchedOrderId = refundedOrderId == firstOrder.id() ? secondOrder.id() : firstOrder.id();
        assertEquals(OrderStatus.REFUNDED, orders.get(refundedOrderId).status());
        assertEquals(OrderStatus.FULFILLED, orders.get(untouchedOrderId).status());
        assertEquals(1000, paymentRefundedCents(refundedOrderId));
        assertEquals(0, paymentRefundedCents(untouchedOrderId));
        assertEquals(100, wallet.account(uid).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void concurrentSameKeyRefundOnSameOrderReturnsExistingRow() throws Exception {
        long uid = uid("bb4");
        Product pack = products.create("rp-bb4", "同单同键并发包", 100, 1000);
        Order order = orders.create(uid, pack.id(), 1, "ro-bb4");
        payments.pay(uid, order.id(), "rp-bb4");
        awaitAllFulfilled(new long[]{order.id()});

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Refund>> results = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            results.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return refunds.refund(uid, order.id(), null, "同单同键", "rk-bb4-same");
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        Refund first = results.get(0).get(20, TimeUnit.SECONDS);
        Refund second = results.get(1).get(20, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals(first.id(), second.id());
        assertEquals(first.refundNo(), second.refundNo());
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_refunds WHERE user_id = ? AND idempotency_key = ?",
                Long.class, uid, "rk-bb4-same"));
        assertEquals(OrderStatus.REFUNDED, orders.get(order.id()).status());
        assertEquals(1000, paymentRefundedCents(order.id()));
        assertEquals(0, wallet.account(uid).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    private void awaitAllFulfilled(long[] orderIds) {
        for (int attempt = 0; attempt < 30; attempt++) {
            fulfillment.runOnce();
            boolean allFulfilled = true;
            for (long orderId : orderIds) {
                if (orders.get(orderId).status() != OrderStatus.FULFILLED) {
                    allFulfilled = false;
                    break;
                }
            }
            if (allFulfilled) {
                return;
            }
        }
        throw new AssertionError("orders not fulfilled");
    }

    @Test
    void nonDivisiblePricePartialRefundsDoNotLeakCredits() {

        long uid = uid("rf5");
        Product pack = products.create("rp-pack5", "非整除包", 3, 1000);
        Order order = orders.create(uid, pack.id(), 1, "ro-rf5");
        payments.pay(uid, order.id(), "rp-rf5");
        fulfillment.runOnce();
        assertTrue(wallet.postpaidCharge(uid, "consume-rf5", 1, LocalDateTime.now(clock)));

        Refund refund = refunds.refund(uid, order.id(), null, "首退", "rk-rf5a");

        assertEquals(666, refund.amountCents());
        CreditLot lot = wallet.lotByOrder(order.id());
        assertEquals(0, lot.remaining());
        assertEquals("REFUNDED", lot.status());

        var drained = assertThrows(PaymentExceptions.RefundNotAllowedException.class,
                () -> refunds.refund(uid, order.id(), null, "再退", "rk-rf5b"));
        assertEquals("无可退金额", drained.getMessage());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void concurrentDistinctKeyRefundsCannotOverRefund() throws Exception {

        long uid = uid("rf6");
        Product pack = products.create("rp-pack6", "并发退款包", 100, 1000);
        Order order = orders.create(uid, pack.id(), 1, "ro-rf6");
        payments.pay(uid, order.id(), "rp-rf6");
        fulfillment.runOnce();

        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<Exception>> results = new java.util.ArrayList<>();
        for (int i = 0; i < 2; i++) {
            final String key = "rk-rf6" + i;
            results.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                try {
                    refunds.refund(uid, order.id(), 600L, "并发退", key);
                    return null;
                } catch (RuntimeException error) {
                    return error;
                }
            }));
        }
        assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS));
        go.countDown();
        int succeeded600 = 0;
        for (java.util.concurrent.Future<Exception> result : results) {
            Exception error = result.get(10, java.util.concurrent.TimeUnit.SECONDS);
            if (error == null) {
                succeeded600++;
            }
        }
        pool.shutdownNow();

        assertTrue(succeeded600 <= 1);
        assertTrue(refundMapper.sumSucceededByPayment(succeededPaymentId(order.id())) <= 600);
        assertEquals(refundMapper.sumSucceededByPayment(succeededPaymentId(order.id())),
                paymentRefundedCents(order.id()));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void partiallyRefundedPaidOrderIsNotFulfilledByLatePaidEvent() {

        long uid = uid("rf7");
        Product pack = products.create("rp-pack7", "先退后到包", 100, 1000);
        Order order = orders.create(uid, pack.id(), 1, "ro-rf7");
        payments.pay(uid, order.id(), "rp-rf7");
        assertEquals(OrderStatus.PAID, orders.get(order.id()).status());

        Refund refund = refunds.refund(uid, order.id(), 400L, "履约前部分退", "rk-rf7a");
        assertEquals(400, refund.amountCents());
        assertEquals(OrderStatus.PAID, orders.get(order.id()).status());


        outbox.findDueByType("order.paid", LocalDateTime.now(clock).plusSeconds(1), 100)
                .stream().filter(event -> event.aggregateId() == order.id())
                .forEach(event -> outbox.markPublished(event.id(), LocalDateTime.now(clock)));
        outboxWriter.append("order", order.id(), "order.paid",
                "{\"orderId\":" + order.id() + "}", LocalDateTime.now(clock));
        double skippedBefore = meterRegistry.counter("fulfillment_skipped_total").count();
        int auditBefore = audits.countByAction("FULFILLMENT_SKIPPED");
        fulfillment.runOnce();
        assertEquals(skippedBefore + 1,
                meterRegistry.counter("fulfillment_skipped_total").count());
        assertEquals(auditBefore + 1, audits.countByAction("FULFILLMENT_SKIPPED"));
        assertTrue(wallet.lots(uid).isEmpty());
        assertEquals(OrderStatus.PAID, orders.get(order.id()).status());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void staleRefundSnapshotAfterConcurrentFulfillmentClawsCredits() {


        long uid = uid("n1u");
        Product pack = products.create("rp-n1", "履约退款竞态包", 100, 1000);
        Order order = orders.create(uid, pack.id(), 1, "ro-n1");
        payments.pay(uid, order.id(), "rp-n1");

        TransactionTemplate outer = new TransactionTemplate(transactionManager);
        outer.executeWithoutResult(status -> {
            Order stale = orders.get(order.id());
            assertEquals(OrderStatus.PAID, stale.status());
            try {
                Thread fulfillmentThread = new Thread(() -> fulfillment.runOnce(), "n1-fulfillment");
                fulfillmentThread.start();
                fulfillmentThread.join(10_000);
                assertFalse(fulfillmentThread.isAlive());
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(error);
            }

            assertEquals(OrderStatus.PAID, orders.get(order.id()).status());

            Refund refund = refunds.refund(uid, order.id(), null, "竞态退款", "rk-n1");
            assertEquals(1000, refund.amountCents());
            CreditLot lot = wallet.lotByOrder(order.id());
            assertNotNull(lot);
            assertEquals(0, lot.remaining());
            assertEquals("REFUNDED", lot.status());
            assertEquals(OrderStatus.REFUNDED, orders.get(order.id()).status());
        });
        assertEquals(0, wallet.account(uid).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void addAvailableRejectsDeltaThatWouldMakeBalanceNegative() {
        long uid = uid("neg1");
        wallet.issueOrderCredits(uid, LOT_SEQ.incrementAndGet(), 5, LocalDateTime.now(clock));
        assertEquals(0, accountMapper.addAvailable(uid, -6, LocalDateTime.now(clock)));
        assertEquals(5, wallet.account(uid).availableCredits());
        assertEquals(1, accountMapper.addAvailable(uid, -5, LocalDateTime.now(clock)));
        assertEquals(0, wallet.account(uid).availableCredits());
    }

    @Test
    void settleReservationLotMismatchRollsBackExplicitlyAndCanBeReleased() {


        long uid = uid("inc1");
        long lotOrderId = LOT_SEQ.incrementAndGet();
        wallet.issueOrderCredits(uid, lotOrderId, 10, LocalDateTime.now(clock));
        var reservation = quota.reserve(uid, "s-inc1", "m-1", "chat", 10);
        assertEquals(10, reservation.reservedCredits());
        jdbc.update("UPDATE wlt_credit_lots SET granted_credits = 1 WHERE source_order_id = ?",
                lotOrderId);

        assertThrows(WalletExceptions.WalletInconsistencyException.class,
                () -> quota.settle(uid, usage(reservation.reservationNo(), 10000, 0, null, null)));

        assertEquals("RESERVED", quota.get(reservation.reservationNo()).status());
        assertEquals(0, wallet.account(uid).availableCredits());
        assertEquals(10, wallet.account(uid).frozenCredits());
        assertEquals(0L, tokenLedger.imbalance());
        assertEquals(0L, payLedger.imbalance());

        quota.release(reservation.reservationNo());
        assertEquals("RELEASED", quota.get(reservation.reservationNo()).status());
        assertEquals(10, wallet.account(uid).availableCredits());
        assertEquals(0, wallet.account(uid).frozenCredits());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void cumulativeSmallPartialRefundsClawCreditsByDelta() {
        long uid = uid("cum1");
        Product pack = products.create("cum-pack", "累计退款", 100, 1000);
        Order order = orders.create(uid, pack.id(), 1, "cum-order");
        payments.pay(uid, order.id(), "cum-pay");
        fulfillment.runOnce();

        for (int index = 1; index <= 20; index++) {
            Refund refund = refunds.refund(uid, order.id(), 1L, "small", "cum-key-" + index);
            assertEquals(1L, refund.amountCents());
        }
        CreditLot afterSmall = wallet.lotByOrder(order.id());
        assertEquals(2L, afterSmall.refundedCredits());
        assertEquals(98L, afterSmall.remaining());
        assertEquals(20L, paymentRefundedCents(order.id()));
        assertEquals(98L, wallet.account(uid).availableCredits());
        assertEquals(OrderStatus.FULFILLED, orders.get(order.id()).status());

        Refund rest = refunds.refund(uid, order.id(), null, "rest", "cum-key-rest");
        assertEquals(980L, rest.amountCents());
        assertEquals(OrderStatus.REFUNDED, orders.get(order.id()).status());
        CreditLot drained = wallet.lotByOrder(order.id());
        assertEquals(100L, drained.refundedCredits());
        assertEquals(0L, drained.remaining());
        assertEquals("REFUNDED", drained.status());
        assertEquals(0L, wallet.account(uid).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void idempotencyKeysRejectChangedPayloads() {
        long uid = uid("hash1");
        Product pack = products.create("hash-pack", "幂等请求", 100, 1000);
        Order order = orders.create(uid, pack.id(), 1, "hash-order");
        payments.pay(uid, order.id(), "hash-pay");
        fulfillment.runOnce();

        Refund first = refunds.refund(uid, order.id(), 200L, "reason", "hash-refund");
        assertEquals(200L, first.amountCents());
        assertThrows(PaymentExceptions.RefundNotAllowedException.class,
                () -> refunds.refund(uid, order.id(), 300L, "reason", "hash-refund"));
        assertEquals(200L, paymentRefundedCents(order.id()));

        var reservation = quota.reserve(uid, "hs", "hm", "chat", 50);
        assertThrows(QuotaExceptions.QuotaConflictException.class,
                () -> quota.reserve(uid, "hs", "hm", "chat", 60));
        quota.release(reservation.reservationNo());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void concurrentSameReservationSettleIsIdempotentAndRejectsChangedPayload() throws Exception {
        long uid = uid("settle1");
        wallet.issueOrderCredits(uid, LOT_SEQ.incrementAndGet(), 1000, LocalDateTime.now(clock));
        var reservation = quota.reserve(uid, "ss", "sm", "chat", 100);
        String reservationNo = reservation.reservationNo();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<QuotaService.SettleResult>> results = new ArrayList<>();
        for (int index = 0; index < 2; index++) {
            results.add(pool.submit(() -> {
                ready.countDown();
                go.await();
                return quota.settle(uid, usage(reservationNo, 2000, 1000, null, null));
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        for (Future<QuotaService.SettleResult> result : results) {
            QuotaService.SettleResult settled = result.get(20, TimeUnit.SECONDS);
            assertEquals("SETTLED", settled.status());
            assertEquals(4L, settled.actualCredits());
            assertEquals(0L, settled.unbilledCredits());
        }
        pool.shutdownNow();

        assertEquals(996L, wallet.account(uid).availableCredits());
        assertEquals(0L, wallet.account(uid).frozenCredits());
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM qt_usages WHERE reservation_no = ?", Long.class,
                reservationNo));
        assertThrows(QuotaExceptions.QuotaConflictException.class,
                () -> quota.settle(uid, usage(reservationNo, 3000, 1000, null, null)));
        assertEquals(996L, wallet.account(uid).availableCredits());
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM qt_usages WHERE reservation_no = ?", Long.class,
                reservationNo));
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void pricingSnapshotIsStoredOnReservationAndUsage() {
        long uid = uid("snap1");
        wallet.issueOrderCredits(uid, LOT_SEQ.incrementAndGet(), 1000, LocalDateTime.now(clock));
        insertRule("mimo", "t-snap", 10, 20, 30, 40, "2026-01-01 00:00:00");
        Long ruleId = jdbc.queryForObject("""
                SELECT id FROM qt_pricing_rules WHERE provider = 'mimo' AND model = 't-snap'
                ORDER BY id DESC LIMIT 1
                """, Long.class);
        var reservation = quota.reserve(uid, "ss-snap", "sm-snap", "chat", 0,
                "mimo", "t-snap", 1000, 0);
        assertEquals(ruleId, reservation.pricingRuleId());
        assertEquals(10L, reservation.inputCreditsPerK());
        assertEquals(20L, reservation.outputCreditsPerK());
        assertEquals(30L, reservation.reasoningCreditsPerK());
        assertEquals(40L, reservation.cachedCreditsPerK());
        var settled = quota.settle(uid, usage(reservation.reservationNo(), 2000, 1000,
                "mimo", "t-snap"));
        assertEquals(40L, settled.actualCredits());
        var row = jdbc.queryForMap("""
                SELECT pricing_rule_id, input_credits_per_k, output_credits_per_k,
                       reasoning_credits_per_k, cached_credits_per_k, actual_credits
                FROM qt_usages WHERE reservation_no = ?
                """, reservation.reservationNo());
        assertEquals(ruleId.longValue(), ((Number) row.get("pricing_rule_id")).longValue());
        assertEquals(10L, ((Number) row.get("input_credits_per_k")).longValue());
        assertEquals(20L, ((Number) row.get("output_credits_per_k")).longValue());
        assertEquals(30L, ((Number) row.get("reasoning_credits_per_k")).longValue());
        assertEquals(40L, ((Number) row.get("cached_credits_per_k")).longValue());
        assertEquals(40L, ((Number) row.get("actual_credits")).longValue());
    }

    @Test
    void reservationPricingSnapshotWinsAfterPricingRuleChange() {
        long uid = uid("snap2");
        wallet.issueOrderCredits(uid, LOT_SEQ.incrementAndGet(), 1000, LocalDateTime.now(clock));
        insertRule("mimo", "t-lock", 10, 0, 0, 0, "2026-01-01 00:00:00");
        Long ruleId = jdbc.queryForObject("""
                SELECT id FROM qt_pricing_rules WHERE provider = 'mimo' AND model = 't-lock'
                ORDER BY id DESC LIMIT 1
                """, Long.class);
        var reservation = quota.reserve(uid, "ss-lock", "sm-lock", "chat", 0,
                "mimo", "t-lock", 1000, 0);
        assertEquals(10, reservation.reservedCredits());
        assertEquals(ruleId, reservation.pricingRuleId());
        assertEquals(10L, reservation.inputCreditsPerK());

        insertRule("mimo", "t-lock", 40, 0, 0, 0, "2026-01-02 00:00:00");
        var settled = quota.settle(uid, usage(reservation.reservationNo(), 2000, 0,
                "mimo", "t-lock"));
        assertEquals(20, settled.actualCredits());
        var usageRow = jdbc.queryForMap("""
                SELECT pricing_rule_id, input_credits_per_k, actual_credits
                FROM qt_usages WHERE reservation_no = ?
                """, reservation.reservationNo());
        assertEquals(ruleId.longValue(),
                ((Number) usageRow.get("pricing_rule_id")).longValue());
        assertEquals(10L, ((Number) usageRow.get("input_credits_per_k")).longValue());
        assertEquals(20L, ((Number) usageRow.get("actual_credits")).longValue());
    }

    @Test
    void leaseRenewalExtendsReservationAndExpiredUsageIsRecovered() {
        long uid = uid("lease1");
        LocalDateTime now = LocalDateTime.now(clock);
        wallet.issueOrderCredits(uid, LOT_SEQ.incrementAndGet(), 1000, now);
        var reservation = quota.reserve(uid, "ss-lease", "sm-lease", "chat", 100);
        String reservationNo = reservation.reservationNo();
        jdbc.update("UPDATE qt_reservations SET expires_at = ? WHERE reservation_no = ?",
                now.minusMinutes(1), reservationNo);
        var renewed = quota.renewLease(reservationNo);
        assertEquals("RESERVED", renewed.status());
        assertTrue(renewed.expiresAt().isAfter(now));
        quota.expireExpired(now);
        assertEquals("RESERVED", quota.get(reservationNo).status());

        jdbc.update("UPDATE qt_reservations SET expires_at = ? WHERE reservation_no = ?",
                now.minusMinutes(1), reservationNo);
        quota.expireExpired(now);
        assertEquals("EXPIRED", quota.get(reservationNo).status());
        assertEquals(1000L, wallet.account(uid).availableCredits());

        var late = quota.settle(uid, usage(reservationNo, 2000, 1000, null, null));
        assertEquals("EXPIRED", late.status());
        assertEquals(4L, late.actualCredits());
        assertEquals(0L, late.unbilledCredits());
        assertTrue(late.charged());
        assertEquals(996L, wallet.account(uid).availableCredits());
        assertEquals(0L, wallet.account(uid).frozenCredits());
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM qt_usages WHERE reservation_no = ?", Long.class,
                reservationNo));
    }

    private void insertRule(String provider, String model, long inputPerK, long outputPerK,
                            long reasoningPerK, long cachedPerK, String effectiveFrom) {
        jdbc.update("""
                INSERT INTO qt_pricing_rules
                    (provider, model, input_credits_per_k, output_credits_per_k,
                     reasoning_credits_per_k, cached_credits_per_k, effective_from, active, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, TRUE, ?)
                """, provider, model, inputPerK, outputPerK, reasoningPerK, cachedPerK,
                effectiveFrom, effectiveFrom);
    }

    private QuotaService.UsageCommand usage(String reservationNo, long prompt, long completion,
                                            String provider, String model) {
        return new QuotaService.UsageCommand(reservationNo, "SUCCESS", prompt, completion,
                0, 0, 0, 1, 0, 0, "chat", LocalDateTime.now(clock), provider, model);
    }

    private QuotaService.UsageCommand usageWithReasoning(String reservationNo, long prompt,
                                                         long completion, long reasoning,
                                                         String provider, String model) {
        return new QuotaService.UsageCommand(reservationNo, "SUCCESS", prompt, completion,
                reasoning, 0, 0, 1, 0, 0, "chat", LocalDateTime.now(clock), provider, model);
    }

    private long uid(String username) {
        try {
            register(username);
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
        return users.findByUsername(username).id();
    }

    private String register(String username) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\","
                + "\"displayName\":\"" + username + "\"}";
        String response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }
}
