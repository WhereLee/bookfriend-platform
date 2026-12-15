package com.bookfriend.foundation.payment.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.outbox.OutboxEvent;
import com.bookfriend.foundation.common.outbox.OutboxMapper;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderItem;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.PaymentStatus;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

class FulfillmentServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 1, 1, 12, 0);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final long USER = 5L;
    private static final long ORDER_ID = 10L;
    private static final long PAYMENT_ID = 7L;

    private OutboxMapper outbox;
    private OrderService orders;
    private WalletService wallet;
    private PaymentMapper payments;
    private AuditService audit;
    private SimpleMeterRegistry metrics;
    private FulfillmentService service;

    @BeforeEach
    void setUp() {
        outbox = mock(OutboxMapper.class);
        orders = mock(OrderService.class);
        wallet = mock(WalletService.class);
        payments = mock(PaymentMapper.class);
        audit = mock(AuditService.class);
        metrics = new SimpleMeterRegistry();
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        service = new FulfillmentService(outbox, orders, wallet, tx, metrics, CLOCK, audit, payments);
    }

    @Test
    void partialRefundOnPaymentSkipsFulfillmentWithoutIssuingCredits() {
        stubEventAndRows(400L);
        when(payments.lockById(PAYMENT_ID)).thenReturn(payment(400L));

        int processed = service.runOnce();

        assertEquals(1, processed);
        verify(orders, never()).markFulfilled(anyLong());
        verify(wallet, never()).issueOrderCredits(anyLong(), anyLong(), anyLong(), any());
        verify(outbox).markPublished(eq(1L), any());
        verify(audit).append(eq("SYSTEM"), eq(0L), eq("FULFILLMENT_SKIPPED"), eq("order"),
                eq(ORDER_ID), eq("{\"reason\":\"REFUND_STARTED\"}"));
        assertEquals(1.0, metrics.counter("fulfillment_skipped_total").count());
    }

    @Test
    void paymentWithoutRefundsClaimsAndIssuesCredits() {
        stubEventAndRows(0L);
        when(payments.lockById(PAYMENT_ID)).thenReturn(payment(0L));
        when(orders.markFulfilled(ORDER_ID)).thenReturn(true);
        when(orders.item(ORDER_ID)).thenReturn(
                new OrderItem(1L, ORDER_ID, 1L, "sku", "name", 100L, 1, 1000L));

        int processed = service.runOnce();

        assertEquals(1, processed);
        verify(wallet).issueOrderCredits(USER, ORDER_ID, 100L, NOW);
        verify(outbox).markPublished(eq(1L), any());
        assertEquals(1.0, metrics.counter("order_fulfilled_total").count());
    }

    private void stubEventAndRows(long ignored) {
        OutboxEvent event = new OutboxEvent(1L, "order", ORDER_ID, "order.paid", "{}", "NEW", 0, NOW, NOW);
        when(outbox.findDueByType(eq("order.paid"), any(), eq(100))).thenReturn(List.of(event));
        Order order = new Order(ORDER_ID, "ORD-1", USER, 1L, "{}", 1, 1000L, OrderStatus.PAID,
                "o-1", NOW.minusMinutes(1), null, null, null, 0, NOW.minusMinutes(2), null, null);
        when(orders.get(ORDER_ID)).thenReturn(order);
        when(orders.lockById(ORDER_ID)).thenReturn(order);
        when(payments.findSucceededByOrder(ORDER_ID)).thenReturn(payment(0L));
    }

    private static Payment payment(long refundedCents) {
        return new Payment(PAYMENT_ID, "PAY-1", ORDER_ID, USER, 1000L, refundedCents, "MOCK",
                PaymentStatus.SUCCEEDED, "MOCK-TXN", "p-1", NOW.minusMinutes(1), null, 0,
                NOW.minusMinutes(2), null);
    }
}
