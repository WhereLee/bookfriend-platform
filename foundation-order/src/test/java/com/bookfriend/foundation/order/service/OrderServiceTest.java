package com.bookfriend.foundation.order.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.idempotency.LegacyHashPolicy;
import com.bookfriend.foundation.common.outbox.OutboxWriter;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.persistence.OrderMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class OrderServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final long USER = 5L;
    private static final long ORDER = 10L;

    private OrderMapper orders;
    private ProductService products;
    private OutboxWriter outbox;
    private AuditService audit;
    private OrderService service;

    @BeforeEach
    void setUp() {
        orders = mock(OrderMapper.class);
        products = mock(ProductService.class);
        outbox = mock(OutboxWriter.class);
        audit = mock(AuditService.class);
        service = new OrderService(orders, products, outbox, audit, CLOCK);
    }

    @Test
    void cancelPendingOrderClosesAndWritesOutbox() {
        Order pending = order(OrderStatus.PENDING_PAYMENT);
        Order closed = order(OrderStatus.CLOSED);
        when(orders.lockById(ORDER)).thenReturn(pending);
        when(orders.close(ORDER, NOW)).thenReturn(1);
        when(orders.findById(ORDER)).thenReturn(closed);

        Order result = service.cancel(USER, ORDER);

        assertEquals(OrderStatus.CLOSED, result.status());
        verify(outbox).append(eq("order"), eq(ORDER), eq("order.closed"),
                contains("CANCELLED"), eq(NOW));
        verify(audit).append(eq("USER"), eq(USER), eq("ORDER_CANCEL"), eq("order"), eq(ORDER),
                contains("CANCELLED"));
    }

    @Test
    void cancelPaidOrderIsRejected() {
        when(orders.lockById(ORDER)).thenReturn(order(OrderStatus.PAID));
        assertThrows(OrderExceptions.OrderStateConflictException.class,
                () -> service.cancel(USER, ORDER));
        verify(orders, never()).close(anyLong(), any());
        verify(outbox, never()).append(any(), anyLong(), any(), any(), any());
    }

    @Test
    void cancelClosedOrderIsIdempotent() {
        Order closed = order(OrderStatus.CLOSED);
        when(orders.lockById(ORDER)).thenReturn(closed);
        assertEquals(OrderStatus.CLOSED, service.cancel(USER, ORDER).status());
        verify(orders, never()).close(anyLong(), any());
        verify(outbox, never()).append(any(), anyLong(), any(), any(), any());
    }

    @Test
    void cancelRejectsOrderWithPaymentInFlight() {
        when(orders.lockById(ORDER)).thenReturn(order(OrderStatus.PENDING_PAYMENT));
        OrderPaymentPort port = mock(OrderPaymentPort.class);
        when(port.hasInFlightPayment(ORDER)).thenReturn(true);

        assertThrows(OrderExceptions.OrderStateConflictException.class,
                () -> guarded(port).cancel(USER, ORDER));

        verify(orders, never()).close(anyLong(), any());
        verify(port, never()).closeActivePayments(anyLong(), anyString(), any());
    }

    @Test
    void cancelClosesOrderThenActivePayments() {
        when(orders.lockById(ORDER)).thenReturn(order(OrderStatus.PENDING_PAYMENT));
        when(orders.close(ORDER, NOW)).thenReturn(1);
        when(orders.findById(ORDER)).thenReturn(order(OrderStatus.CLOSED));
        OrderPaymentPort port = mock(OrderPaymentPort.class);
        when(port.hasInFlightPayment(ORDER)).thenReturn(false);
        when(port.closeActivePayments(ORDER, "ORDER_CANCELLED", NOW)).thenReturn(1);

        Order result = guarded(port).cancel(USER, ORDER);

        assertEquals(OrderStatus.CLOSED, result.status());
        InOrder lockOrder = inOrder(orders, port);
        lockOrder.verify(orders).lockById(ORDER);
        lockOrder.verify(port).hasInFlightPayment(ORDER);
        lockOrder.verify(orders).close(ORDER, NOW);
        lockOrder.verify(port).closeActivePayments(ORDER, "ORDER_CANCELLED", NOW);
    }

    @Test
    void closeExpiredSkipsInFlightPaymentAndClosesActivePaymentsOnTimeout() {
        Order pending = order(OrderStatus.PENDING_PAYMENT);
        when(orders.findExpired(any(), any(), anyInt())).thenReturn(List.of(pending));
        when(orders.lockById(ORDER)).thenReturn(pending);
        OrderPaymentPort port = mock(OrderPaymentPort.class);
        when(port.hasInFlightPayment(ORDER)).thenReturn(true);

        assertEquals(0, guarded(port).closeExpired(15, 100));
        verify(orders, never()).close(anyLong(), any());
        verify(port, never()).closeActivePayments(anyLong(), anyString(), any());

        when(port.hasInFlightPayment(ORDER)).thenReturn(false);
        when(orders.close(ORDER, NOW)).thenReturn(1);
        when(port.closeActivePayments(ORDER, "ORDER_TIMEOUT", NOW)).thenReturn(1);

        assertEquals(1, guarded(port).closeExpired(15, 100));
        verify(port).closeActivePayments(ORDER, "ORDER_TIMEOUT", NOW);
        verify(outbox).append(eq("order"), eq(ORDER), eq("order.closed"),
                contains("TIMEOUT"), eq(NOW));
    }

    @Test
    void searchRejectsInvalidPaginationAndStatus() {
        assertThrows(IllegalArgumentException.class,
                () -> service.searchUser(USER, null, null, null, 0, 101));
        assertThrows(IllegalArgumentException.class,
                () -> service.searchUser(USER, "BOGUS", null, null, 0, 20));
        assertThrows(IllegalArgumentException.class,
                () -> service.searchAdmin(USER, null, null, NOW, NOW.minusDays(1), 0, 20));
        verify(orders, never()).searchByUser(anyLong(), any(), any(), any(), anyInt(), anyInt());
    }

    private static Order order(OrderStatus status) {
        return new Order(ORDER, "ORD-1", USER, 1L, "{}", 1, 100, status, "k-1",
                status == OrderStatus.PENDING_PAYMENT ? null : NOW,
                null, status == OrderStatus.CLOSED ? NOW : null, null, 0, NOW, null, null);
    }

    private OrderService guarded(OrderPaymentPort port) {
        return new OrderService(orders, products, outbox, audit, new LegacyHashPolicy(""),
                CLOCK, port);
    }
}
