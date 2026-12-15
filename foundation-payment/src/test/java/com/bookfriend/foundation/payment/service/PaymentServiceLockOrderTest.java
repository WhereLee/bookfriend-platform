package com.bookfriend.foundation.payment.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.idempotency.LegacyHashPolicy;
import com.bookfriend.foundation.common.outbox.OutboxWriter;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.PaymentStatus;
import com.bookfriend.foundation.payment.persistence.PaymentCallbackMapper;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.wallet.service.WalletService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class PaymentServiceLockOrderTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final long USER_ID = 5L;
    private static final long ORDER_ID = 10L;
    private static final long PAYMENT_ID = 7L;
    private static final String PAYMENT_NO = "PAY-1";

    private PaymentMapper payments;
    private OrderService orders;
    private WalletService wallet;
    private PaymentService service;

    @BeforeEach
    void setUp() {
        payments = mock(PaymentMapper.class);
        PaymentCallbackMapper callbacks = mock(PaymentCallbackMapper.class);
        RefundService refunds = mock(RefundService.class);
        orders = mock(OrderService.class);
        wallet = mock(WalletService.class);
        OutboxWriter outbox = mock(OutboxWriter.class);
        AuditService audit = mock(AuditService.class);
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        service = new PaymentService(payments, callbacks, refunds, orders, wallet, outbox, audit,
                new SimpleMeterRegistry(), new LegacyHashPolicy("2099-01-01T00:00:00"), tx, CLOCK);
    }

    @Test
    void confirmMockLocksOrderBeforePayment() {
        Payment payment = payment(PaymentStatus.INITIATED, NOW.minusMinutes(5));
        Order order = order(OrderStatus.PENDING_PAYMENT);
        when(payments.findByPaymentNo(PAYMENT_NO)).thenReturn(payment);
        when(orders.lockById(ORDER_ID)).thenReturn(order);
        when(payments.lockByPaymentNo(PAYMENT_NO)).thenReturn(payment);
        when(payments.markPaying(eq(PAYMENT_ID), any())).thenReturn(1);
        when(payments.markSucceeded(eq(PAYMENT_ID), anyString(), any())).thenReturn(1);

        service.confirmMock(USER_ID, PAYMENT_NO);

        InOrder lockOrder = inOrder(orders, payments);
        lockOrder.verify(orders).lockById(ORDER_ID);
        lockOrder.verify(payments).lockByPaymentNo(PAYMENT_NO);
    }

    @Test
    void closeStalePaymentsLocksOrderBeforePaymentAndUsesConditionalUpdate() {
        Payment payment = payment(PaymentStatus.INITIATED, NOW.minusMinutes(30));
        when(payments.findStaleCandidateIds(any(), eq(200))).thenReturn(List.of(PAYMENT_ID));
        when(payments.findById(PAYMENT_ID)).thenReturn(payment);
        when(orders.lockById(ORDER_ID)).thenReturn(order(OrderStatus.PENDING_PAYMENT));
        when(payments.lockById(PAYMENT_ID)).thenReturn(payment);
        when(payments.markExpiredIfStale(eq(PAYMENT_ID), any(), any())).thenReturn(1);

        int changed = service.closeStalePayments(15);

        assertEquals(1, changed);
        InOrder lockOrder = inOrder(orders, payments);
        lockOrder.verify(orders).lockById(ORDER_ID);
        lockOrder.verify(payments).lockById(PAYMENT_ID);
        lockOrder.verify(payments).markExpiredIfStale(eq(PAYMENT_ID), any(), any());
    }

    private static Payment payment(PaymentStatus status, LocalDateTime createdAt) {
        return new Payment(PAYMENT_ID, PAYMENT_NO, ORDER_ID, USER_ID, 1000L, 0L, "MOCK", status,
                null, "p-1", null, null, 0, createdAt, null);
    }

    private static Order order(OrderStatus status) {
        return new Order(ORDER_ID, "ORD-1", USER_ID, 1L, "{}", 1, 1000L, status, "o-1", null,
                null, null, null, 0, NOW.minusMinutes(10), null, null);
    }
}
