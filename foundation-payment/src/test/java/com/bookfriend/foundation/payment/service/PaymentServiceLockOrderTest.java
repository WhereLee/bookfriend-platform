package com.bookfriend.foundation.payment.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.idempotency.LegacyHashPolicy;
import com.bookfriend.foundation.common.outbox.OutboxWriter;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.channel.ChannelNotifyUrlResolver;
import com.bookfriend.foundation.payment.channel.ChannelPayment;
import com.bookfriend.foundation.payment.channel.PaymentChannelClient;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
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
import java.util.concurrent.atomic.AtomicReference;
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
    private static final String CHANNEL_PAYMENT_NO = "MPAY-1";

    private PaymentMapper payments;
    private OrderService orders;
    private PaymentChannelClient channel;
    private ChannelNotifyUrlResolver notifyUrls;
    private PaymentService service;

    @BeforeEach
    void setUp() {
        payments = mock(PaymentMapper.class);
        RefundService refunds = mock(RefundService.class);
        orders = mock(OrderService.class);
        WalletService wallet = mock(WalletService.class);
        OutboxWriter outbox = mock(OutboxWriter.class);
        AuditService audit = mock(AuditService.class);
        PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        channel = mock(PaymentChannelClient.class);
        notifyUrls = mock(ChannelNotifyUrlResolver.class);
        when(notifyUrls.resolve()).thenReturn("http://127.0.0.1:8081/api/payments/mock/callback");
        service = new PaymentService(payments, refunds, orders, wallet, outbox, audit,
                new SimpleMeterRegistry(), new LegacyHashPolicy("2099-01-01T00:00:00"), tx, CLOCK,
                channel, notifyUrls, 15, 200L, 50, 5000L);
    }

    @Test
    void confirmMockLocksOrderBeforePaymentAndAppliesChannelConfirmedState() {
        AtomicReference<Payment> state = new AtomicReference<>(payment(PaymentStatus.INITIATED,
                CHANNEL_PAYMENT_NO));
        when(payments.findByPaymentNo(PAYMENT_NO)).thenAnswer(invocation -> state.get());
        when(payments.lockByPaymentNo(PAYMENT_NO)).thenAnswer(invocation -> state.get());
        when(orders.lockById(ORDER_ID)).thenReturn(order(OrderStatus.PENDING_PAYMENT));
        when(payments.markPaying(eq(PAYMENT_ID), any())).thenAnswer(invocation -> {
            state.set(payment(PaymentStatus.PAYING, CHANNEL_PAYMENT_NO));
            return 1;
        });
        when(channel.confirmPayment(eq(CHANNEL_PAYMENT_NO), any())).thenAnswer(invocation -> {
            state.set(payment(PaymentStatus.SUCCEEDED, CHANNEL_PAYMENT_NO));
            return new ChannelPayment(CHANNEL_PAYMENT_NO, PAYMENT_NO, 1000L, "PAID",
                    "http://mock-pay/cashier", NOW.plusMinutes(15), "MPTXN-1", NOW, null, NOW,
                    NOW);
        });

        Payment result = service.confirmMock(USER_ID, PAYMENT_NO);

        assertEquals(PaymentStatus.SUCCEEDED, result.status());
        InOrder lockOrder = inOrder(orders, payments);
        lockOrder.verify(orders).lockById(ORDER_ID);
        lockOrder.verify(payments).lockByPaymentNo(PAYMENT_NO);
    }

    @Test
    void confirmMockFailsClosedWhenChannelUnavailable() {
        AtomicReference<Payment> state = new AtomicReference<>(payment(PaymentStatus.INITIATED,
                null));
        when(payments.findByPaymentNo(PAYMENT_NO)).thenAnswer(invocation -> state.get());
        when(payments.lockByPaymentNo(PAYMENT_NO)).thenAnswer(invocation -> state.get());
        when(orders.lockById(ORDER_ID)).thenReturn(order(OrderStatus.PENDING_PAYMENT));
        when(payments.markPaying(eq(PAYMENT_ID), any())).thenAnswer(invocation -> {
            state.set(payment(PaymentStatus.PAYING, null));
            return 1;
        });
        when(payments.revertPayingToInitiated(eq(PAYMENT_ID), any())).thenAnswer(invocation -> {
            state.set(payment(PaymentStatus.INITIATED, null));
            return 1;
        });
        when(channel.createPayment(any())).thenThrow(new PaymentChannelException(
                PaymentChannelException.Kind.UNAVAILABLE, "down", 0));
        when(channel.queryPaymentByMerchantNo(anyString())).thenThrow(new PaymentChannelException(
                PaymentChannelException.Kind.UNAVAILABLE, "down", 0));

        assertThrows(PaymentExceptions.PaymentChannelUnavailableException.class,
                () -> service.confirmMock(USER_ID, PAYMENT_NO));
        assertEquals(PaymentStatus.INITIATED, state.get().status());
        verify(payments).revertPayingToInitiated(eq(PAYMENT_ID), any());
    }

    @Test
    void confirmMockRejectsCancelledOrderWithoutStartingPayment() {
        AtomicReference<Payment> state = new AtomicReference<>(payment(PaymentStatus.INITIATED,
                CHANNEL_PAYMENT_NO));
        when(payments.findByPaymentNo(PAYMENT_NO)).thenAnswer(invocation -> state.get());
        when(payments.lockByPaymentNo(PAYMENT_NO)).thenAnswer(invocation -> state.get());
        when(orders.lockById(ORDER_ID)).thenReturn(order(OrderStatus.CLOSED));

        assertThrows(PaymentExceptions.PaymentConflictException.class,
                () -> service.confirmMock(USER_ID, PAYMENT_NO));

        assertEquals(PaymentStatus.INITIATED, state.get().status());
        verify(payments, never()).markPaying(anyLong(), any());
        verify(channel, never()).confirmPayment(anyString(), any());
    }

    @Test
    void confirmMockRejectsPayingPaymentWhenOrderWasClosed() {
        AtomicReference<Payment> state = new AtomicReference<>(payment(PaymentStatus.PAYING,
                CHANNEL_PAYMENT_NO));
        when(payments.findByPaymentNo(PAYMENT_NO)).thenAnswer(invocation -> state.get());
        when(payments.lockByPaymentNo(PAYMENT_NO)).thenAnswer(invocation -> state.get());
        when(orders.lockById(ORDER_ID)).thenReturn(order(OrderStatus.CLOSED));

        assertThrows(PaymentExceptions.PaymentConflictException.class,
                () -> service.confirmMock(USER_ID, PAYMENT_NO));

        assertEquals(PaymentStatus.PAYING, state.get().status());
        verify(channel, never()).confirmPayment(anyString(), any());
    }

    @Test
    void channelSyncRevertsPayingWhenChannelStillNotStarted() {
        AtomicReference<Payment> state = new AtomicReference<>(payment(PaymentStatus.PAYING,
                CHANNEL_PAYMENT_NO));
        when(payments.findByPaymentNo(PAYMENT_NO)).thenAnswer(invocation -> state.get());
        when(orders.lockById(ORDER_ID)).thenReturn(order(OrderStatus.PENDING_PAYMENT));
        when(payments.lockByPaymentNo(PAYMENT_NO)).thenAnswer(invocation -> state.get());
        when(channel.queryPayment(CHANNEL_PAYMENT_NO)).thenReturn(new ChannelPayment(
                CHANNEL_PAYMENT_NO, PAYMENT_NO, 1000L, "INITIATED", "http://mock-pay/cashier",
                NOW.plusMinutes(15), null, null, null, NOW.minusMinutes(1), NOW.minusMinutes(1)));
        when(payments.revertPayingToInitiated(eq(PAYMENT_ID), any())).thenAnswer(invocation -> {
            state.set(payment(PaymentStatus.INITIATED, CHANNEL_PAYMENT_NO));
            return 1;
        });

        Payment result = service.syncFromChannel(PAYMENT_NO);

        assertEquals(PaymentStatus.INITIATED, result.status());
        InOrder lockOrder = inOrder(orders, payments);
        lockOrder.verify(orders).lockById(ORDER_ID);
        lockOrder.verify(payments).lockByPaymentNo(PAYMENT_NO);
        lockOrder.verify(payments).revertPayingToInitiated(eq(PAYMENT_ID), any());
    }

    @Test
    void closeStalePaymentsLocksOrderBeforePaymentAndUsesConditionalUpdate() {
        Payment payment = payment(PaymentStatus.INITIATED, null, NOW.minusMinutes(30));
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

    private static Payment payment(PaymentStatus status, String channelPaymentNo) {
        return payment(status, channelPaymentNo, NOW.minusMinutes(5));
    }

    private static Payment payment(PaymentStatus status, String channelPaymentNo,
                                   LocalDateTime createdAt) {
        return new Payment(PAYMENT_ID, PAYMENT_NO, ORDER_ID, USER_ID, 1000L, 0L, "MOCK", status,
                null, "p-1", null, null, 0, createdAt, null, channelPaymentNo,
                channelPaymentNo == null ? null : "http://mock-pay/cashier",
                NOW.plusMinutes(15), "INITIATED", NOW.minusMinutes(1));
    }

    private static Order order(OrderStatus status) {
        return new Order(ORDER_ID, "ORD-1", USER_ID, 1L, "{}", 1, 1000L, status, "o-1", null,
                null, null, null, 0, NOW.minusMinutes(10), null, null);
    }
}
