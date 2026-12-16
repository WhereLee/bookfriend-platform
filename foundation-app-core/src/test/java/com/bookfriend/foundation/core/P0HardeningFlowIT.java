package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.core.payment.InProcessPaymentChannelClient;
import com.bookfriend.foundation.core.payment.PaymentTestSupport;
import com.bookfriend.foundation.core.recon.ReconService;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.callback.PaymentCallbackInboxWorker;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.service.FulfillmentService;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import com.bookfriend.foundation.payment.service.PaymentService;
import com.bookfriend.foundation.payment.service.RefundService;
import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.persistence.QuotaMapper;
import com.bookfriend.foundation.quota.service.QuotaExceptions;
import com.bookfriend.foundation.quota.service.QuotaService;
import com.bookfriend.foundation.wallet.domain.CreditLot;
import com.bookfriend.foundation.wallet.persistence.PayLedgerMapper;
import com.bookfriend.foundation.wallet.persistence.TokenLedgerMapper;
import com.bookfriend.foundation.wallet.service.WalletService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class P0HardeningFlowIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-p0-uploads-");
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
    private ProductService products;

    @Autowired
    private OrderService orders;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private RefundService refundService;

    @Autowired
    private FulfillmentService fulfillment;

    @Autowired
    private QuotaService quota;

    @Autowired
    private QuotaMapper quotaMapper;

    @Autowired
    private WalletService wallet;

    @Autowired
    private PayLedgerMapper payLedger;

    @Autowired
    private TokenLedgerMapper tokenLedger;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ReconService recon;

    @Autowired
    private Clock clock;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private InProcessPaymentChannelClient channel;

    @Autowired
    private PaymentCallbackInboxWorker inboxWorker;

    @AfterEach
    void resetChannel() {
        channel.reset();
    }

    @Test
    void createIntentAndConfirmMockConcurrentlyNeverDeadlocksOrDuplicatesActivePayments()
            throws Exception {
        User user = accounts.register("p0payuser", "Password123", "p0payuser");
        Product pack = products.create("p0-pay-pack", "P0 支付并发包", 100, 1000);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            int rounds = concurrencyRounds();
            for (int round = 0; round < rounds; round++) {
                Order order = orders.create(user.id(), pack.id(), 1, "p0-order-" + round);
                Payment intent = paymentService.createIntent(user.id(), order.id(),
                        "p0-intent-" + round);
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                final int currentRound = round;
                Future<Object> competingIntent = pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        return paymentService.createIntent(user.id(), order.id(),
                                "p0-conflict-" + currentRound);
                    } catch (PaymentExceptions.PaymentConflictException expected) {
                        return "conflict";
                    } catch (RuntimeException error) {
                        return error;
                    }
                });
                Future<Payment> confirmation = pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return paymentService.confirmMock(user.id(), intent.paymentNo());
                });
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                go.countDown();

                Object competingResult = competingIntent.get(20, TimeUnit.SECONDS);
                assertTrue(!(competingResult instanceof RuntimeException),
                        () -> "unexpected createIntent failure: " + competingResult);
                Payment paid = confirmation.get(20, TimeUnit.SECONDS);
                assertEquals("SUCCEEDED", paid.status().name());
                assertEquals(OrderStatus.PAID, orders.get(order.id()).status());
                assertEquals(1L, jdbc.queryForObject(
                        "SELECT COUNT(*) FROM pay_payments WHERE order_id = ?",
                        Long.class, order.id()));
                assertEquals(0L, jdbc.queryForObject("""
                        SELECT COUNT(*) FROM pay_payments
                        WHERE order_id = ? AND status IN ('INITIATED','PAYING')
                        """, Long.class, order.id()));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void expiredReservationBlocksRefundUntilUsageReportedAndLateUsageIsBilled() {
        User user = accounts.register("p0refunduser", "Password123", "p0refunduser");
        Product pack = products.create("p0-refund-pack", "P0 退款套利包", 100, 1000);
        Order order = orders.create(user.id(), pack.id(), 1, "p0-refund-order");
        paymentService.pay(user.id(), order.id(), "p0-refund-pay");
        awaitFulfilled(order.id());
        LocalDateTime now = LocalDateTime.now(clock);

        Reservation reservation = quota.reserve(user.id(), "p0-session", "p0-msg", "chat", 80);
        assertEquals(80, reservation.reservedCredits());
        assertEquals(20, wallet.account(user.id()).availableCredits());
        assertEquals(80, wallet.account(user.id()).frozenCredits());

        jdbc.update("UPDATE qt_reservations SET expires_at = ? WHERE reservation_no = ?",
                now.minusMinutes(1), reservation.reservationNo());
        assertTrue(quota.expireExpired(now) >= 1);
        assertEquals("EXPIRED", quota.get(reservation.reservationNo()).status());
        assertEquals(100, wallet.account(user.id()).availableCredits());
        assertEquals(0, wallet.account(user.id()).frozenCredits());

        PaymentExceptions.RefundNotAllowedException blocked = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> refundService.refund(user.id(), order.id(), null, "过期套利", "p0-refund-1"));
        assertTrue(blocked.getMessage().contains("额度预留"));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?", Long.class, order.id()));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT refunded_cents FROM pay_payments WHERE order_id = ?",
                Long.class, order.id()));

        var settled = quota.settle(user.id(), new QuotaService.UsageCommand(
                reservation.reservationNo(), "SUCCESS", 80_000, 0, 0, 0, 0, 1, 0, 0,
                "chat", now, null, null));
        assertEquals("EXPIRED", settled.status());
        assertEquals(80, settled.actualCredits());
        assertEquals(0, settled.unbilledCredits());
        assertTrue(settled.charged());
        assertEquals(20, wallet.account(user.id()).availableCredits());
        Reservation late = quota.get(reservation.reservationNo());
        assertEquals("EXPIRED", late.status());
        assertEquals(80, late.actualCredits());
        assertEquals(0, late.unbilledCredits());
        var usage = jdbc.queryForMap("""
                SELECT actual_credits, unbilled_credits FROM qt_usages
                WHERE reservation_no = ?
                """, reservation.reservationNo());
        assertEquals(80L, ((Number) usage.get("actual_credits")).longValue());
        assertEquals(0L, ((Number) usage.get("unbilled_credits")).longValue());

        assertThrows(PaymentExceptions.RefundNotAllowedException.class,
                () -> refundService.refund(user.id(), order.id(), 1000L, "超额退款", "p0-refund-2"));
        Refund refund = refundService.refund(user.id(), order.id(), null, "可退部分", "p0-refund-3");
        assertEquals(RefundStatus.SUCCEEDED, refund.status());
        assertEquals(200L, refund.amountCents());
        CreditLot lot = wallet.lotByOrder(order.id());
        assertNotNull(lot);
        assertEquals(80L, lot.consumedCredits());
        assertEquals(20L, lot.refundedCredits());
        assertEquals(0L, lot.remaining());
        assertEquals("REFUNDED", lot.status());
        assertEquals(OrderStatus.FULFILLED, orders.get(order.id()).status());
        assertEquals(200L, jdbc.queryForObject(
                "SELECT refunded_cents FROM pay_payments WHERE order_id = ?",
                Long.class, order.id()));
        assertEquals(0, wallet.account(user.id()).availableCredits());
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());

        ReconService.Report before = recon.run("test");
        assertTrue(before.diffJson().contains("\"name\":\"refundClawConsistency\",\"ok\":true"));
        assertTrue(before.diffJson().contains("\"name\":\"usageUserScoped\",\"ok\":true"));
        try {
            jdbc.update("""
                    UPDATE wlt_credit_lots SET refunded_credits = refunded_credits + 1
                    WHERE source_order_id = ?
                    """, order.id());
            jdbc.update("UPDATE qt_usages SET user_id = NULL WHERE reservation_no = ?",
                    reservation.reservationNo());
            ReconService.Report broken = recon.run("test");
            assertTrue(broken.diffJson().contains(
                    "\"name\":\"refundClawConsistency\",\"ok\":false"));
            assertTrue(broken.diffJson().contains(
                    "\"name\":\"usageUserScoped\",\"ok\":false"));
        } finally {
            jdbc.update("""
                    UPDATE wlt_credit_lots SET refunded_credits = refunded_credits - 1
                    WHERE source_order_id = ?
                    """, order.id());
            jdbc.update("UPDATE qt_usages SET user_id = ? WHERE reservation_no = ?",
                    user.id(), reservation.reservationNo());
        }
    }

    @Test
    void postpaidUnbilledIsScopedByUserAndCollectedAfterTopUp() {
        User user = accounts.register("p0postpaid", "Password123", "p0postpaid");
        LocalDateTime now = LocalDateTime.now(clock);
        jdbc.update("""
                INSERT INTO qta_credit_limits
                    (user_id, credit_limit_credits, updated_at, updated_by)
                VALUES (?, 1000, ?, 0)
                """, user.id(), now);
        var settled = quota.settle(user.id(), new QuotaService.UsageCommand(
                "postpaid:p0-job-1", "SUCCESS", 30_000, 15_000, 0, 0, 0, 1, 0, 0,
                "chat", now, null, null));
        assertEquals("POSTPAID", settled.status());
        assertEquals(0, settled.actualCredits());
        assertEquals(60, settled.unbilledCredits());
        var usageRow = jdbc.queryForMap("""
                SELECT user_id, actual_credits, unbilled_credits FROM qt_usages
                WHERE reservation_no = ?
                """, "postpaid:p0-job-1");
        assertEquals(user.id(), ((Number) usageRow.get("user_id")).longValue());
        assertEquals(0L, ((Number) usageRow.get("actual_credits")).longValue());
        assertEquals(60L, ((Number) usageRow.get("unbilled_credits")).longValue());

        QuotaExceptions.QuotaConflictException blocked = assertThrows(
                QuotaExceptions.QuotaConflictException.class,
                () -> quota.reserve(user.id(), "p0-postpaid", "m-1", "chat", 10));
        assertTrue(blocked.getMessage().contains("超额用量"));

        assertTrue(wallet.issueOrderCredits(user.id(), 99301, 100, now));
        Reservation reservation = quota.reserve(user.id(), "p0-postpaid", "m-2", "chat", 10);
        assertEquals(10, reservation.reservedCredits());
        var cleared = jdbc.queryForMap("""
                SELECT actual_credits, unbilled_credits FROM qt_usages
                WHERE reservation_no = ?
                """, "postpaid:p0-job-1");
        assertEquals(60L, ((Number) cleared.get("actual_credits")).longValue());
        assertEquals(0L, ((Number) cleared.get("unbilled_credits")).longValue());
        assertEquals(30, wallet.account(user.id()).availableCredits());
        assertEquals(10, wallet.account(user.id()).frozenCredits());
        assertEquals(0L, tokenLedger.imbalance());
        quota.release(reservation.reservationNo());
    }

    @Test
    void renewLeaseRechecksExpiryAndRejectsTerminalAndUnboundedRenewals() {
        User user = accounts.register("p0leaseuser", "Password123", "p0leaseuser");
        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(user.id(), 99101, 1000, now));
        Reservation reservation = quota.reserve(user.id(), "p0-lease", "m-1", "chat", 50);
        jdbc.update("UPDATE qt_reservations SET expires_at = ? WHERE reservation_no = ?",
                now.minusMinutes(1), reservation.reservationNo());
        assertTrue(quotaMapper.findExpired(now, 100).stream()
                .anyMatch(candidate -> candidate.reservationNo().equals(reservation.reservationNo())));

        Reservation renewed = quota.renewLease(reservation.reservationNo());
        assertEquals("RESERVED", renewed.status());
        assertEquals(1, renewed.renewCount());
        assertEquals(0, quotaMapper.markExpiredIfDue(reservation.reservationNo(), now));
        assertEquals("RESERVED", quota.get(reservation.reservationNo()).status());
        assertEquals(50, wallet.account(user.id()).frozenCredits());

        for (int count = 1; count < 8; count++) {
            assertEquals("RESERVED", quota.renewLease(reservation.reservationNo()).status());
        }
        assertEquals(8, quota.get(reservation.reservationNo()).renewCount());
        QuotaExceptions.QuotaConflictException capped = assertThrows(
                QuotaExceptions.QuotaConflictException.class,
                () -> quota.renewLease(reservation.reservationNo()));
        assertTrue(capped.getMessage().contains("上限"));
        assertEquals("RELEASED", quota.release(reservation.reservationNo()).status());
        assertThrows(QuotaExceptions.QuotaConflictException.class,
                () -> quota.renewLease(reservation.reservationNo()));
        assertEquals("RELEASED", quota.get(reservation.reservationNo()).status());
        assertEquals(1000, wallet.account(user.id()).availableCredits());

        Reservation expiredMax = quota.reserve(user.id(), "p0-lease", "m-2", "chat", 10);
        jdbc.update("UPDATE qt_reservations SET max_lease_at = ? WHERE reservation_no = ?",
                now.minusMinutes(1), expiredMax.reservationNo());
        assertThrows(QuotaExceptions.QuotaConflictException.class,
                () -> quota.renewLease(expiredMax.reservationNo()));
        assertEquals("RESERVED", quota.get(expiredMax.reservationNo()).status());
        quota.release(expiredMax.reservationNo());
    }

    @Test
    void outstandingUnbilledBlocksReservationAndIsCollectedAfterTopUp() {
        User user = accounts.register("p0unbilled", "Password123", "p0unbilled");
        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(user.id(), 99201, 3, now));
        Reservation first = quota.reserve(user.id(), "p0-unbilled", "m-1", "chat", 2);
        assertEquals(2, first.reservedCredits());
        var settled = quota.settle(user.id(), new QuotaService.UsageCommand(
                first.reservationNo(), "SUCCESS", 30_000, 15_000, 0, 0, 0, 1, 0, 0,
                "chat", now, null, null));
        assertEquals(3, settled.actualCredits());
        assertEquals(57, settled.unbilledCredits());
        assertEquals(0, wallet.account(user.id()).availableCredits());
        assertEquals(57, quota.get(first.reservationNo()).unbilledCredits());

        QuotaExceptions.QuotaConflictException blocked = assertThrows(
                QuotaExceptions.QuotaConflictException.class,
                () -> quota.reserve(user.id(), "p0-unbilled", "m-2", "chat", 10));
        assertTrue(blocked.getMessage().contains("超额用量"));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM qt_reservations WHERE user_id = ?", Long.class, user.id()));

        assertTrue(wallet.issueOrderCredits(user.id(), 99202, 100, now));
        Reservation second = quota.reserve(user.id(), "p0-unbilled", "m-3", "chat", 10);
        assertEquals(10, second.reservedCredits());
        Reservation cleared = quota.get(first.reservationNo());
        assertEquals(60, cleared.actualCredits());
        assertEquals(0, cleared.unbilledCredits());
        var usageRow = jdbc.queryForMap("""
                SELECT actual_credits, unbilled_credits FROM qt_usages
                WHERE reservation_no = ?
                """, first.reservationNo());
        assertEquals(60L, ((Number) usageRow.get("actual_credits")).longValue());
        assertEquals(0L, ((Number) usageRow.get("unbilled_credits")).longValue());
        assertEquals(33, wallet.account(user.id()).availableCredits());
        assertEquals(10, wallet.account(user.id()).frozenCredits());
        assertEquals(0L, tokenLedger.imbalance());
        quota.release(second.reservationNo());
    }

    @Test
    void lateSuccessClosesNewerActiveIntentAndRejectsDuplicateExternalTxn() throws Exception {
        User user = accounts.register("p0lateuser", "Password123", "p0lateuser");
        Product pack = products.create("p0-late-pack", "P0 迟到支付包", 100, 1000);
        Order order = orders.create(user.id(), pack.id(), 1, "p0-late-order");
        Payment first = paymentService.createIntent(user.id(), order.id(), "p0-late-intent-a");
        LocalDateTime now = LocalDateTime.now(clock);
        jdbc.update("UPDATE pay_payments SET created_at = ? WHERE payment_no = ?",
                now.minusMinutes(30), first.paymentNo());
        assertTrue(paymentService.closeStalePayments(15) >= 1);
        assertEquals("EXPIRED", paymentService.get(first.paymentNo()).status().name());
        Payment second = paymentService.createIntent(user.id(), order.id(), "p0-late-intent-b");
        assertEquals("INITIATED", second.status().name());

        String externalA = "MOCK-LATE-A-" + UUID.randomUUID();
        channel.simulatePaymentSuccess(first.paymentNo(), externalA);
        PaymentTestSupport.awaitInbox("late success A processed", inboxWorker,
                () -> "PROCESSED".equals(PaymentTestSupport.inboxStatus(jdbc, first.paymentNo(),
                        externalA))
                        && "SUCCEEDED".equals(PaymentTestSupport.paymentStatus(jdbc,
                        first.paymentNo())));
        assertEquals(OrderStatus.PAID, orders.get(order.id()).status());
        assertEquals("SUCCEEDED", paymentService.get(first.paymentNo()).status().name());
        assertEquals("CLOSED", paymentService.get(second.paymentNo()).status().name());
        assertEquals(0L, PaymentTestSupport.scalar(jdbc,
                "SELECT COUNT(*) FROM pay_refunds WHERE order_id = ?", order.id()));
        assertThrows(PaymentExceptions.PaymentConflictException.class,
                () -> paymentService.confirmMock(user.id(), second.paymentNo()));

        String externalB = "MOCK-LATE-B-" + UUID.randomUUID();
        channel.simulatePaymentSuccess(second.paymentNo(), externalB);
        PaymentTestSupport.awaitInbox("late success B processed", inboxWorker,
                () -> "PROCESSED".equals(PaymentTestSupport.inboxStatus(jdbc, second.paymentNo(),
                        externalB))
                        && "SUCCEEDED".equals(PaymentTestSupport.paymentStatus(jdbc,
                        second.paymentNo())));
        PaymentTestSupport.await("late refund B completes asynchronously", () -> {
            long refunded = PaymentTestSupport.scalar(jdbc,
                    "SELECT refunded_cents FROM pay_payments WHERE payment_no = ?",
                    second.paymentNo());
            long succeeded = PaymentTestSupport.scalar(jdbc, """
                    SELECT COUNT(*) FROM pay_refunds
                    WHERE order_id = ? AND status = 'SUCCEEDED'
                    """, order.id());
            return refunded == 1000L && succeeded == 1L;
        });
        Payment refundedSecond = paymentService.get(second.paymentNo());
        assertEquals("SUCCEEDED", refundedSecond.status().name());
        assertEquals(1000L, refundedSecond.refundedCents());
        assertEquals(0L, paymentService.get(first.paymentNo()).refundedCents());
        assertEquals(OrderStatus.PAID, orders.get(order.id()).status());
        assertEquals(1000L, PaymentTestSupport.scalar(jdbc, """
                SELECT COALESCE(SUM(refunded_cents), 0) FROM pay_payments WHERE order_id = ?
                """, order.id()));
        assertEquals("LATE_PAYMENT_AUTO_REFUND", jdbc.queryForObject("""
                SELECT reason FROM pay_refunds WHERE order_id = ? AND status = 'SUCCEEDED'
                """, String.class, order.id()));
        assertEquals(0L, payLedger.imbalance());
        assertEquals(0L, tokenLedger.imbalance());

        Product otherPack = products.create("p0-callback-pack", "P0 回调流水包", 10, 100);
        Order otherOrder = orders.create(user.id(), otherPack.id(), 1, "p0-callback-order");
        Payment otherPayment = paymentService.createIntent(user.id(), otherOrder.id(),
                "p0-callback-intent");
        String crossBody = new String(channel.buildCallbackPayload(otherPayment.paymentNo(),
                externalA, 100, "FAILED", "duplicate"), StandardCharsets.UTF_8);
        PaymentTestSupport.callback(mvc, crossBody, PaymentTestSupport.newNonce(),
                        PaymentTestSupport.CALLBACK_SECRET)
                .andExpect(status().isConflict());
        assertEquals("INITIATED", paymentService.get(otherPayment.paymentNo()).status().name());
        assertEquals(OrderStatus.PENDING_PAYMENT, orders.get(otherOrder.id()).status());
        assertEquals(0L, PaymentTestSupport.scalar(jdbc,
                "SELECT COUNT(*) FROM pay_callbacks WHERE payment_no = ?",
                otherPayment.paymentNo()));
    }

    private void awaitFulfilled(long orderId) {
        for (int attempt = 0; attempt < 30; attempt++) {
            fulfillment.runOnce();
            if (orders.get(orderId).status() == OrderStatus.FULFILLED) {
                return;
            }
        }
        assertFalse(true, "order was not fulfilled: " + orderId);
    }

    private static int concurrencyRounds() {
        String configured = System.getenv("BOOKFRIEND_CONCURRENCY_ROUNDS");
        if (configured == null || configured.isBlank()) {
            return 25;
        }
        try {
            return Math.max(1, Integer.parseInt(configured.trim()));
        } catch (NumberFormatException error) {
            return 25;
        }
    }
}
