package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.account.domain.User;
import com.bookfriend.foundation.account.service.AccountService;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderExceptions;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.service.FulfillmentService;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import com.bookfriend.foundation.payment.service.PaymentService;
import com.bookfriend.foundation.payment.service.RefundService;
import com.bookfriend.foundation.quota.domain.Reservation;
import com.bookfriend.foundation.quota.service.QuotaExceptions;
import com.bookfriend.foundation.quota.service.QuotaService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest(properties = "bookfriend.idempotency.legacy-null-grace-until=2020-01-01T00:00:00")
@Testcontainers
class LegacyIdempotencyCutoffIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-cutoff-uploads-");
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
    private JdbcTemplate jdbc;

    @Test
    void expiredLegacyNullKeysAreRejectedForOrderPaymentReservationAndRefund() {
        User user = accounts.register("cutoff_user", "Password123", "cutoffuser");
        Product product = products.create("cutoff-pack", "Cutoff 包", 1000, 1000);

        Order order = orders.create(user.id(), product.id(), 1, "cutoff-order-key");
        jdbc.update("UPDATE ord_orders SET request_hash = NULL WHERE id = ?", order.id());
        OrderExceptions.OrderStateConflictException orderError = assertThrows(
                OrderExceptions.OrderStateConflictException.class,
                () -> orders.create(user.id(), product.id(), 1, "cutoff-order-key"));
        assertTrue(orderError.getMessage().contains("截止"), orderError.getMessage());

        Order payOrder = orders.create(user.id(), product.id(), 1, "cutoff-pay-order");
        Payment payment = payments.createIntent(user.id(), payOrder.id(), "cutoff-pay-key");
        jdbc.update("UPDATE pay_payments SET request_hash = NULL WHERE id = ?", payment.id());
        PaymentExceptions.PaymentConflictException paymentError = assertThrows(
                PaymentExceptions.PaymentConflictException.class,
                () -> payments.createIntent(user.id(), payOrder.id(), "cutoff-pay-key"));
        assertTrue(paymentError.getMessage().contains("截止"), paymentError.getMessage());

        Order fulfilled = orders.create(user.id(), product.id(), 1, "cutoff-fulfilled-order");
        payments.pay(user.id(), fulfilled.id(), "cutoff-fulfilled-pay");
        awaitFulfilled(fulfilled.id());

        Reservation reservation = quota.reserve(user.id(), "cutoff-session", "cutoff-msg", "chat", 10);
        jdbc.update("UPDATE qt_reservations SET request_hash = NULL WHERE reservation_no = ?",
                reservation.reservationNo());
        QuotaExceptions.QuotaConflictException quotaError = assertThrows(
                QuotaExceptions.QuotaConflictException.class,
                () -> quota.reserve(user.id(), "cutoff-session", "cutoff-msg", "chat", 10));
        assertTrue(quotaError.getMessage().contains("截止"), quotaError.getMessage());
        quota.release(reservation.reservationNo());

        Refund refund = refunds.refund(user.id(), fulfilled.id(), 200L, "cutoff refund",
                "cutoff-refund-key");
        assertNotNull(refund);
        jdbc.update("UPDATE pay_refunds SET request_hash = NULL WHERE id = ?", refund.id());
        PaymentExceptions.RefundNotAllowedException refundError = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> refunds.refund(user.id(), fulfilled.id(), 200L, "cutoff refund",
                        "cutoff-refund-key"));
        assertTrue(refundError.getMessage().contains("截止"), refundError.getMessage());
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
