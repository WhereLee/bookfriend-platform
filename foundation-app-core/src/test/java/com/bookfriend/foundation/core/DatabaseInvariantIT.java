package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.PaymentStatus;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.service.PaymentService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest(properties = {
        "spring.data.redis.host=127.0.0.1",
        "spring.data.redis.port=1",
        "spring.data.redis.timeout=300ms",
        "spring.data.redis.connect-timeout=300ms",
        "bookfriend.mq.enabled=false"
})
@Testcontainers
class DatabaseInvariantIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-invariant-uploads-");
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
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private Clock clock;

    @Test
    void oldPaymentOrderLockOrderDeadlocksWhileUnifiedOrderFirstOrderDoesNot() throws Exception {
        User user = accounts.register("abba_user", "Password123", "abba");
        Product product = products.create("abba-pack", "ABBA 包", 100, 100);
        Order order = orders.create(user.id(), product.id(), 1, "abba-order");
        Payment payment = payments.createIntent(user.id(), order.id(), "abba-pay");

        List<String> abba = runAbba(order.id(), payment.id());
        assertEquals(1, abba.stream().filter("deadlock"::equals).count(),
                "expected exactly one deadlock victim, got " + abba);
        assertEquals(1, abba.stream().filter("ok"::equals).count(),
                "expected one surviving transaction, got " + abba);

        List<String> unified = runUnified(order.id(), payment.id());
        assertEquals(List.of("ok", "ok"), unified,
                "unified order->payment lock order must not deadlock");
    }

    @Test
    void paymentStatusEnumAndActiveOrderGeneratedColumnStayInSync() {
        User user = accounts.register("generated_user", "Password123", "generated");
        Product product = products.create("generated-pack", "生成列包", 100, 100);
        assertEquals(Arrays.stream(PaymentStatus.values()).map(Enum::name).toList(),
                enumValues("pay_payments", "status"));
        assertEquals(Arrays.stream(RefundStatus.values()).map(Enum::name).toList(),
                enumValues("pay_refunds", "status"));
        assertEquals(Arrays.stream(OrderStatus.values()).map(Enum::name).toList(),
                enumValues("ord_orders", "status"));
        assertEquals(List.of("RECEIVED", "PROCESSING", "PROCESSED", "RETRY", "DEAD"),
                enumValues("pay_callbacks", "status"));
        assertEquals(List.of("RESERVED", "SETTLED", "RELEASED", "EXPIRED"),
                enumValues("qt_reservations", "status"));
        assertEquals(List.of("SUCCESS", "CANCELLED", "ERROR"),
                enumValues("qt_usages", "outcome"));
        assertEquals(List.of("DRAFT", "SCHEDULED", "ACTIVE", "ENDED"),
                enumValues("fs_activities", "status"));
        assertEquals(List.of("ACTIVE", "RELEASED"), enumValues("fs_allocations", "status"));

        String expression = jdbc.queryForObject("""
                SELECT GENERATION_EXPRESSION FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'pay_payments'
                  AND column_name = 'active_order_id'
                """, String.class);
        assertNotNull(expression);
        String normalized = expression.toLowerCase(Locale.ROOT);
        assertTrue(normalized.contains("initiated") && normalized.contains("paying")
                && normalized.contains("order_id"), expression);

        for (PaymentStatus status : PaymentStatus.values()) {
            Order order = orders.create(user.id(), product.id(), 1, "generated-order-" + status);
            Payment payment = payments.createIntent(user.id(), order.id(),
                    "generated-pay-" + status);
            jdbc.update("UPDATE pay_payments SET status = ? WHERE id = ?", status.name(),
                    payment.id());
            Long activeOrderId = jdbc.queryForObject("""
                    SELECT active_order_id FROM pay_payments WHERE id = ?
                    """, Long.class, payment.id());
            if (status == PaymentStatus.INITIATED || status == PaymentStatus.PAYING) {
                assertEquals(order.id(), activeOrderId, "active status must generate order_id: " + status);
            } else {
                assertNull(activeOrderId, "terminal status must clear active_order_id: " + status);
            }
        }

        Order duplicateOrder = orders.create(user.id(), product.id(), 1, "generated-dup-order");
        LocalDateTime now = LocalDateTime.now(clock);
        jdbc.update("""
                INSERT INTO pay_payments
                    (payment_no, order_id, user_id, amount_cents, channel, status,
                     idempotency_key, version, created_at, updated_at)
                VALUES (?, ?, ?, 100, 'MOCK', 'INITIATED', ?, 0, ?, ?)
                """, "PAY-GEN-DUP-1", duplicateOrder.id(), user.id(), "gen-dup-key-1", now, now);
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO pay_payments
                    (payment_no, order_id, user_id, amount_cents, channel, status,
                     idempotency_key, version, created_at, updated_at)
                VALUES (?, ?, ?, 100, 'MOCK', 'INITIATED', ?, 0, ?, ?)
                """, "PAY-GEN-DUP-2", duplicateOrder.id(), user.id(), "gen-dup-key-2", now, now));
    }

    private List<String> enumValues(String table, String column) {
        String columnType = jdbc.queryForObject("""
                SELECT COLUMN_TYPE FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, String.class, table, column);
        assertNotNull(columnType, table + "." + column);
        String inner = columnType.substring(columnType.indexOf('(') + 1, columnType.lastIndexOf(')'));
        return Arrays.stream(inner.split(",")).map(value -> value.trim().replace("'", "")).toList();
    }

    private List<String> runAbba(long orderId, long paymentId) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch firstLocks = new CountDownLatch(2);
            Callable<String> orderFirst = () -> lockPair(orderId, paymentId, true, firstLocks);
            Callable<String> paymentFirst = () -> lockPair(orderId, paymentId, false, firstLocks);
            Future<String> left = pool.submit(orderFirst);
            Future<String> right = pool.submit(paymentFirst);
            List<String> results = new ArrayList<>();
            results.add(left.get(20, TimeUnit.SECONDS));
            results.add(right.get(20, TimeUnit.SECONDS));
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private List<String> runUnified(long orderId, long paymentId) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            Callable<String> path = () -> {
                start.await(5, TimeUnit.SECONDS);
                return lockPair(orderId, paymentId, true, null);
            };
            Future<String> left = pool.submit(path);
            Future<String> right = pool.submit(path);
            start.countDown();
            return List.of(left.get(20, TimeUnit.SECONDS), right.get(20, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private String lockPair(long orderId, long paymentId, boolean orderFirst,
                            CountDownLatch firstLocks) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        try {
            return transaction.execute(status -> {
                if (orderFirst) {
                    lockOrder(orderId);
                    rendezvous(firstLocks);
                    lockPayment(paymentId);
                } else {
                    lockPayment(paymentId);
                    rendezvous(firstLocks);
                    lockOrder(orderId);
                }
                return "ok";
            });
        } catch (PessimisticLockingFailureException deadlock) {
            return "deadlock";
        } catch (DataAccessException error) {
            return "error:" + error.getClass().getSimpleName();
        }
    }

    private void rendezvous(CountDownLatch firstLocks) {
        if (firstLocks == null) {
            return;
        }
        firstLocks.countDown();
        try {
            if (!firstLocks.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("lock rendezvous timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("lock rendezvous interrupted", interrupted);
        }
    }

    private void lockOrder(long orderId) {
        jdbc.queryForObject("SELECT id FROM ord_orders WHERE id = ? FOR UPDATE", Long.class,
                orderId);
    }

    private void lockPayment(long paymentId) {
        jdbc.queryForObject("SELECT id FROM pay_payments WHERE id = ? FOR UPDATE", Long.class,
                paymentId);
    }
}
