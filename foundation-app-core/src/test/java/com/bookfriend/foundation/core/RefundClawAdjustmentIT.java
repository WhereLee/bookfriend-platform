package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.core.payment.RefundClawAdjustmentService;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.service.FulfillmentService;
import com.bookfriend.foundation.payment.service.PaymentService;
import com.bookfriend.foundation.payment.service.RefundService;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest
@Testcontainers
class RefundClawAdjustmentIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-claw-uploads-");
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> "1");
        registry.add("spring.data.redis.timeout", () -> "300ms");
        registry.add("spring.data.redis.connect-timeout", () -> "300ms");
        registry.add("bookfriend.mq.enabled", () -> "false");
        registry.add("bookfriend.uploads.dir", UPLOAD_DIR::toString);
    }

    @Autowired
    private AccountService accounts;

    @Autowired
    private ProductService products;

    @Autowired
    private OrderService orders;

    @Autowired
    private PaymentService payments;

    @Autowired
    private FulfillmentService fulfillment;

    @Autowired
    private RefundService refunds;

    @Autowired
    private RefundClawAdjustmentService adjustments;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MeterRegistry metrics;

    @Test
    void overClawIsCreditedBackIdempotentlyAndUnderClawStaysManual() throws Exception {
        Order overOrder = createRefundedOrder("claw_over", "claw-over-pack", "claw-over");
        Order underOrder = createRefundedOrder("claw_under", "claw-under-pack", "claw-under");
        long overUser = jdbc.queryForObject("SELECT user_id FROM ord_orders WHERE id = ?",
                Long.class, overOrder.id());
        long underUser = jdbc.queryForObject("SELECT user_id FROM ord_orders WHERE id = ?",
                Long.class, underOrder.id());

        jdbc.update("UPDATE wlt_credit_lots SET refunded_credits = refunded_credits + 2 WHERE source_order_id = ?",
                overOrder.id());
        jdbc.update("UPDATE wlt_accounts SET available_credits = available_credits - 2 WHERE user_id = ?",
                overUser);
        jdbc.update("UPDATE wlt_credit_lots SET refunded_credits = refunded_credits - 2 WHERE source_order_id = ?",
                underOrder.id());
        jdbc.update("UPDATE wlt_accounts SET available_credits = available_credits + 2 WHERE user_id = ?",
                underUser);

        RefundClawAdjustmentService.Differences diffs = adjustments.differences();
        assertEquals(2, diffs.rows().size());
        RefundClawAdjustmentService.Difference over = findDiff(diffs, overOrder.id());
        RefundClawAdjustmentService.Difference under = findDiff(diffs, underOrder.id());
        assertEquals(2L, over.diffCredits());
        assertEquals(-2L, under.diffCredits());
        assertEquals(2.0, metrics.get("refund_claw_drift_orders").gauge().value());
        assertEquals(4.0, metrics.get("refund_claw_drift_credits").gauge().value());

        RefundClawAdjustmentService.AdjustmentPlan plan = adjustments.dryRun("claw-batch-over",
                List.of(overOrder.id()));
        assertFalse(plan.existingBatch());
        assertEquals(1, plan.items().size());
        assertEquals(RefundClawAdjustmentService.OVER_CLAW, plan.items().get(0).kind());
        assertEquals(2L, plan.items().get(0).credits());
        assertEquals(0L, count("SELECT COUNT(*) FROM wlt_claw_adjustments"));
        assertEquals(798L, available(overUser));

        RefundClawAdjustmentService.ApplyResult applied = adjustments.apply("claw-batch-over",
                List.of(overOrder.id()));
        assertFalse(applied.idempotent());
        assertEquals(1, applied.applied());
        assertEquals(2L, applied.totalOverClawCredits());
        assertEquals(200L, lotRefunded(overOrder.id()));
        assertEquals(800L, available(overUser));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM wlt_claw_adjustments
                WHERE batch_key = 'claw-batch-over' AND status = 'APPLIED'
                """));
        String afterSnapshot = jdbc.queryForObject("""
                SELECT after_snapshot FROM wlt_claw_adjustments WHERE batch_key = 'claw-batch-over'
                """, String.class).replace(" ", "");
        assertTrue(afterSnapshot.contains("\"accountAvailable\":800"), afterSnapshot);
        assertTrue(afterSnapshot.contains("\"refundedCredits\":200"), afterSnapshot);
        assertTrue(afterSnapshot.contains("\"lotId\":" + lotId(overOrder.id())), afterSnapshot);
        assertTrue(afterSnapshot.contains("\"paymentId\":" + paymentId(overOrder.id())), afterSnapshot);
        assertLedger("clawadjust:claw-batch-over:" + overOrder.id(), 2L);
        assertTrue(count("""
                SELECT COUNT(*) FROM common_audit WHERE action = 'REFUND_CLAW_ADJUST'
                  AND target_type = 'order' AND target_id = %d
                """.formatted(overOrder.id())) >= 1);

        RefundClawAdjustmentService.Differences afterOver = adjustments.differences();
        assertEquals(1, afterOver.rows().size());
        assertEquals(underOrder.id(), afterOver.rows().get(0).orderId());

        RefundClawAdjustmentService.ApplyResult replay = adjustments.apply("claw-batch-over",
                List.of(overOrder.id()));
        assertTrue(replay.idempotent());
        assertEquals(0, replay.applied());
        assertEquals(1, replay.skipped());
        assertEquals(800L, available(overUser));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM wlt_claw_adjustments WHERE batch_key = 'claw-batch-over'
                """));
        assertThrows(RefundClawAdjustmentService.BatchConflictException.class,
                () -> adjustments.apply("claw-batch-over", List.of(underOrder.id())));

        RefundClawAdjustmentService.ApplyResult manual = adjustments.apply("claw-batch-under",
                List.of(underOrder.id()));
        assertEquals(0, manual.applied());
        assertEquals(1, manual.skipped());
        assertEquals(RefundClawAdjustmentService.UNDER_CLAW, manual.items().get(0).kind());
        assertEquals("PENDING_MANUAL", manual.items().get(0).status());
        assertEquals(198L, lotRefunded(underOrder.id()));
        assertEquals(802L, available(underUser));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM wlt_claw_adjustments WHERE batch_key = 'claw-batch-under'
                """));

        RefundClawAdjustmentService.ApplyResult manualAgain = adjustments.apply("claw-batch-under",
                List.of(underOrder.id()));
        assertTrue(manualAgain.idempotent());
        RefundClawAdjustmentService.ApplyResult manualNewBatch = adjustments.apply("claw-batch-under-2",
                List.of(underOrder.id()));
        assertEquals(0, manualNewBatch.applied());
        assertEquals(1, manualNewBatch.skipped());
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM wlt_claw_adjustments
                WHERE order_id = %d AND status = 'PENDING_MANUAL'
                """.formatted(underOrder.id())));
        assertEquals(198L, lotRefunded(underOrder.id()));
        assertEquals(802L, available(underUser));

        jdbc.update("UPDATE wlt_credit_lots SET refunded_credits = refunded_credits + 1 WHERE source_order_id = ?",
                overOrder.id());
        jdbc.update("UPDATE wlt_accounts SET available_credits = available_credits - 1 WHERE user_id = ?",
                overUser);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<RefundClawAdjustmentService.ApplyResult>> futures = new ArrayList<>();
            for (int index = 0; index < 2; index++) {
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return adjustments.apply("claw-batch-concurrent", List.of(overOrder.id()));
                }));
            }
            start.countDown();
            int appliedCount = 0;
            for (Future<RefundClawAdjustmentService.ApplyResult> future : futures) {
                RefundClawAdjustmentService.ApplyResult result = future.get(30, TimeUnit.SECONDS);
                appliedCount += result.applied();
            }
            assertEquals(1, appliedCount);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(200L, lotRefunded(overOrder.id()));
        assertEquals(800L, available(overUser));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM wlt_claw_adjustments WHERE batch_key = 'claw-batch-concurrent'
                """));
        assertLedger("clawadjust:claw-batch-concurrent:" + overOrder.id(), 1L);
        assertEquals(1, adjustments.differences().rows().size());
        assertEquals(0.0, metrics.get("refund_claw_over_claw_orders").gauge().value());
        assertEquals(1.0, metrics.get("refund_claw_under_claw_orders").gauge().value());
    }

    private Order createRefundedOrder(String username, String sku, String prefix) {
        User user = accounts.register(username, "Password123", username);
        Product product = products.create(sku, "Claw 商品", 1000, 1000);
        Order order = orders.create(user.id(), product.id(), 1, prefix + "-order");
        payments.pay(user.id(), order.id(), prefix + "-pay");
        awaitFulfilled(order.id());
        Refund refund = refunds.refund(user.id(), order.id(), 200L, "claw test", prefix + "-refund");
        assertEquals(RefundStatus.SUCCEEDED, refund.status());
        assertEquals(200L, lotRefunded(order.id()));
        return order;
    }

    private RefundClawAdjustmentService.Difference findDiff(
            RefundClawAdjustmentService.Differences diffs, long orderId) {
        return diffs.rows().stream().filter(row -> row.orderId() == orderId).findFirst()
                .orElseThrow();
    }

    private void awaitFulfilled(long orderId) {
        for (int attempt = 0; attempt < 30; attempt++) {
            fulfillment.runOnce();
            if (orders.get(orderId).status() == OrderStatus.FULFILLED) {
                return;
            }
        }
        throw new AssertionError("order was not fulfilled: " + orderId);
    }

    private void assertLedger(String key, long expectedCredits) {
        assertEquals(1L, count("SELECT COUNT(*) FROM wlt_token_txns WHERE idempotency_key = '"
                + key + "'"));
        var txn = jdbc.queryForMap("SELECT id FROM wlt_token_txns WHERE idempotency_key = '" + key + "'");
        long txnId = ((Number) txn.get("id")).longValue();
        var entries = jdbc.queryForList("""
                SELECT account_code, direction, amount_credits FROM wlt_token_entries
                WHERE txn_id = ? ORDER BY id
                """, txnId);
        assertEquals(2, entries.size(), entries.toString());
        assertEquals("PLATFORM_ISSUANCE", entries.get(0).get("account_code"));
        assertEquals("D", entries.get(0).get("direction"));
        assertEquals(expectedCredits, ((Number) entries.get(0).get("amount_credits")).longValue());
        assertEquals("USER_CREDIT", entries.get(1).get("account_code"));
        assertEquals("C", entries.get(1).get("direction"));
        assertEquals(expectedCredits, ((Number) entries.get(1).get("amount_credits")).longValue());
        assertEquals(0L, jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE WHEN direction = 'D' THEN amount_credits ELSE 0 END), 0)
                     - COALESCE(SUM(CASE WHEN direction = 'C' THEN amount_credits ELSE 0 END), 0)
                FROM wlt_token_entries
                """, Long.class));
    }

    private long count(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? 0 : value;
    }

    private long available(long userId) {
        return jdbc.queryForObject("SELECT available_credits FROM wlt_accounts WHERE user_id = ?",
                Long.class, userId);
    }

    private long lotRefunded(long orderId) {
        return jdbc.queryForObject(
                "SELECT refunded_credits FROM wlt_credit_lots WHERE source_order_id = ?",
                Long.class, orderId);
    }

    private long lotId(long orderId) {
        return jdbc.queryForObject("SELECT id FROM wlt_credit_lots WHERE source_order_id = ?",
                Long.class, orderId);
    }

    private long paymentId(long orderId) {
        return jdbc.queryForObject("""
                SELECT id FROM pay_payments WHERE order_id = ? AND status = 'SUCCEEDED'
                ORDER BY id LIMIT 1
                """, Long.class, orderId);
    }
}
