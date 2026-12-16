package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.core.idempotency.LegacyIdempotencyBackfillService;
import com.bookfriend.foundation.core.idempotency.LegacyIdempotencyMonitor;
import com.bookfriend.foundation.flashsale.domain.Activity;
import com.bookfriend.foundation.flashsale.service.FlashSaleService;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.service.FulfillmentService;
import com.bookfriend.foundation.payment.service.PaymentService;
import com.bookfriend.foundation.payment.service.RefundService;
import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.service.QuotaService;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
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
class LegacyIdempotencyBackfillIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-backfill-uploads-");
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
    private QuotaService quota;

    @Autowired
    private FlashSaleService flashSales;

    @Autowired
    private LegacyIdempotencyBackfillService backfill;

    @Autowired
    private LegacyIdempotencyMonitor monitor;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private Clock clock;

    @Test
    void dryRunApplyIsIdempotentAndReportsAmbiguousRows() throws Exception {
        User user = accounts.register("legacy_backfill", "Password123", "legacybackfill");
        Product product = products.create("legacy-pack", "Legacy 包", 1000, 1000);
        LocalDateTime now = LocalDateTime.now(clock);

        Order normal = orders.create(user.id(), product.id(), 1, "legacy-normal-order");
        Activity activity = flashSales.create(product.id(), "legacy flash", 0, 5, 5,
                now.minusMinutes(1), now.plusHours(1));
        Order flash = flashSales.purchase(user.id(), activity.id(), "legacy-flash-order");
        assertNotNull(flash);

        Order paidOrder = orders.create(user.id(), product.id(), 1, "legacy-paid-order");
        payments.pay(user.id(), paidOrder.id(), "legacy-paid-pay");
        awaitFulfilled(paidOrder.id());
        Refund refund = refunds.refund(user.id(), paidOrder.id(), 200L, "legacy claw",
                "legacy-refund-key");
        assertNotNull(refund);

        Order payOrder = orders.create(user.id(), product.id(), 1, "legacy-pay-order");
        Payment payment = payments.createIntent(user.id(), payOrder.id(), "legacy-pay-intent");
        Reservation reservation = quota.reserve(user.id(), "legacy-session", "legacy-msg", "chat", 10);

        jdbc.update("UPDATE ord_orders SET request_hash = NULL WHERE id IN (?, ?, ?)",
                normal.id(), flash.id(), paidOrder.id());
        jdbc.update("UPDATE pay_refunds SET request_hash = NULL WHERE id = ?", refund.id());
        jdbc.update("UPDATE pay_payments SET request_hash = NULL WHERE id = ?", payment.id());
        jdbc.update("UPDATE qt_reservations SET request_hash = NULL WHERE reservation_no = ?",
                reservation.reservationNo());

        LegacyIdempotencyBackfillService.Plan plan = backfill.plan();
        Map<String, LegacyIdempotencyBackfillService.Action> actions = plan.actions().stream()
                .collect(Collectors.toMap(action -> action.table() + ":" + action.id(),
                        Function.identity()));
        assertEquals(4, actions.size());
        assertTrue(actions.containsKey("ord_orders:" + normal.id()));
        assertTrue(actions.containsKey("ord_orders:" + flash.id()));
        assertTrue(actions.containsKey("ord_orders:" + paidOrder.id()));
        assertEquals("order.flashsale", actions.get("ord_orders:" + flash.id()).rule());
        assertEquals("order.normal", actions.get("ord_orders:" + normal.id()).rule());
        assertTrue(actions.containsKey("pay_refunds:" + refund.id()));
        assertEquals(List.of("pay_payments", "qt_reservations"),
                plan.ambiguous().stream().map(LegacyIdempotencyBackfillService.Ambiguous::table)
                        .toList());

        LegacyIdempotencyBackfillService.ApplyResult applied = backfill.apply(plan);
        assertEquals(4, applied.planned());
        assertEquals(4, applied.updated());
        assertEquals(0, applied.skipped());
        for (LegacyIdempotencyBackfillService.Action action : plan.actions()) {
            String table = action.table();
            String hashColumn = table + (table.equals("ord_orders") ? ".id" : ".id");
            String stored = jdbc.queryForObject("SELECT request_hash FROM " + table
                    + " WHERE id = ?", String.class, action.id());
            assertEquals(action.hash(), stored, "hash mismatch for " + hashColumn);
        }
        assertNull(jdbc.queryForObject("SELECT request_hash FROM pay_payments WHERE id = ?",
                String.class, payment.id()));
        assertNull(jdbc.queryForObject(
                "SELECT request_hash FROM qt_reservations WHERE reservation_no = ?",
                String.class, reservation.reservationNo()));
        assertTrue(jdbc.queryForObject("""
                SELECT COUNT(*) FROM common_audit WHERE action = 'LEGACY_IDEMPOTENCY_BACKFILL'
                """, Long.class) >= 4L);

        monitor.refresh();
        assertEquals(2, monitor.total());
        assertEquals(0, monitor.count("orders"));
        assertEquals(0, monitor.count("refunds"));
        assertEquals(1, monitor.count("payments"));
        assertEquals(1, monitor.count("reservations"));
        assertEquals(1.0, metrics.get("legacy_null_hash_remaining").tag("resource", "payments")
                .gauge().value());
        assertEquals(1.0, metrics.get("legacy_null_hash_cutoff_configured").gauge().value());

        LegacyIdempotencyBackfillService.Plan rerun = backfill.plan();
        assertTrue(rerun.actions().isEmpty());
        assertEquals(2, rerun.ambiguous().size());
        LegacyIdempotencyBackfillService.ApplyResult second = backfill.apply(rerun);
        assertEquals(0, second.updated());
        assertEquals(0, second.skipped());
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
}
