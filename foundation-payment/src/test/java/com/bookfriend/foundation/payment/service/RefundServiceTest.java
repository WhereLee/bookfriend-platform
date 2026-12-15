package com.bookfriend.foundation.payment.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.idempotency.LegacyHashPolicy;
import com.bookfriend.foundation.common.idempotency.RequestFingerprint;
import com.bookfriend.foundation.common.quota.QuotaSettlementGuard;
import com.bookfriend.foundation.order.domain.Order;
import com.bookfriend.foundation.order.domain.OrderItem;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.PaymentStatus;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.payment.persistence.RefundMapper;
import com.bookfriend.foundation.wallet.domain.CreditLot;
import com.bookfriend.foundation.wallet.service.WalletService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class RefundServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 1, 1, 12, 0);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final long USER = 5L;
    private static final long ORDER_ID = 10L;
    private static final long PAYMENT_ID = 7L;

    private RefundMapper refunds;
    private PaymentMapper payments;
    private OrderService orders;
    private WalletService wallet;
    private AuditService audit;
    private RefundService service;

    @BeforeEach
    void setUp() {
        refunds = mock(RefundMapper.class);
        payments = mock(PaymentMapper.class);
        orders = mock(OrderService.class);
        wallet = mock(WalletService.class);
        audit = mock(AuditService.class);
        QuotaSettlementGuard quotaGuard = userId -> false;
        LegacyHashPolicy legacyHashPolicy = new LegacyHashPolicy("2099-01-01T00:00:00");
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any()))
                .thenReturn(new SimpleTransactionStatus());
        service = new RefundService(refunds, payments, orders, wallet, audit, null,
                quotaGuard, legacyHashPolicy,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                transactionManager, CLOCK, 168);
    }

    @Test
    void partialRefundAccumulatesRefundedCentsWithoutMarkingOrderRefunded() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 0L);
        when(payments.addRefunded(eq(PAYMENT_ID), eq(400L), any())).thenReturn(1);
        when(refunds.findByUserAndKey(USER, "k1")).thenReturn(null, refund("k1", 400L));
        when(refunds.lastInsertId()).thenReturn(21L);
        when(refunds.markSucceeded(eq(21L), any())).thenReturn(1);

        Refund result = service.refund(USER, ORDER_ID, 400L, "部分退", "k1");

        assertEquals(400L, result.amountCents());
        assertEquals(RefundStatus.SUCCEEDED, result.status());
        verify(payments).addRefunded(eq(PAYMENT_ID), eq(400L), any());
        verify(wallet).postPaymentRefund(eq(USER), anyString(), eq(ORDER_ID), eq(400L),
                anyString(), any());
        verify(orders, never()).markRefunded(anyLong());
        verify(refunds).markSucceeded(eq(21L), any());
        verify(refunds, never()).findForShareByUserAndKey(anyLong(), anyString());
    }

    @Test
    void refundUsesLockedPaymentRefundedCentsAndMarksRefundedWhenCleared() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 400L);
        when(payments.addRefunded(eq(PAYMENT_ID), eq(600L), any())).thenReturn(1);
        when(refunds.findByUserAndKey(USER, "k2")).thenReturn(null, refund("k2", 600L));
        when(refunds.lastInsertId()).thenReturn(22L);
        when(refunds.markSucceeded(eq(22L), any())).thenReturn(1);

        Refund result = service.refund(USER, ORDER_ID, null, "退清", "k2");

        assertEquals(600L, result.amountCents());
        verify(payments).addRefunded(eq(PAYMENT_ID), eq(600L), any());
        verify(orders).markRefunded(ORDER_ID);
        verify(refunds, never()).findForShareByUserAndKey(anyLong(), anyString());
    }

    @Test
    void refundUpperBoundReadsLockedPaymentRefundedCents() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 400L);

        PaymentExceptions.RefundNotAllowedException error = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> service.refund(USER, ORDER_ID, 700L, "超额", "k3"));

        assertEquals("超过可退上限", error.getMessage());
        verify(payments, never()).addRefunded(anyLong(), anyLong(), any());
        verify(refunds, never()).insert(anyString(), anyLong(), anyLong(), anyLong(), anyLong(),
                any(), anyString(), anyString(), any());
    }

    @Test
    void idempotentReplayReturnsExistingWithoutLockingPayment() {
        Refund existing = refund("k4", 1000L);
        when(refunds.findByUserAndKey(USER, "k4")).thenReturn(existing);

        Refund result = service.refund(USER, ORDER_ID, null, "重放", "k4");

        assertEquals(existing, result);
        verify(payments, never()).lockById(anyLong());
        verify(payments, never()).findSucceededByOrder(anyLong());
        verify(orders, never()).lockById(anyLong());
        verify(wallet, never()).lockAccount(anyLong());
    }

    @Test
    void legacyNullHashReplayIsRejectedAfterGraceCutoff() {
        Refund existing = refund("k-legacy", 1000L);
        when(refunds.findByUserAndKey(USER, "k-legacy")).thenReturn(existing);
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        RefundService expiredPolicy = new RefundService(refunds, payments, orders, wallet, audit,
                null, userId -> false, new LegacyHashPolicy("2026-01-01T00:00:00"),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), transactionManager,
                CLOCK, 168);

        assertThrows(PaymentExceptions.RefundNotAllowedException.class,
                () -> expiredPolicy.refund(USER, ORDER_ID, null, "重放", "k-legacy"));

        verify(payments, never()).lockById(anyLong());
    }

    @Test
    void nullAndExplicitSameAmountReplayUseCanonicalHash() {
        Refund existing = new Refund(21L, "REF-1", USER, ORDER_ID, PAYMENT_ID, 1000L,
                "reason", RefundStatus.SUCCEEDED, "k-canon", NOW, null, NOW,
                RequestFingerprint.of("refund", ORDER_ID, 1000L, "reason"));
        when(refunds.findByUserAndKey(USER, "k-canon")).thenReturn(existing);

        assertEquals(existing, service.refund(USER, ORDER_ID, null, "reason", "k-canon"));
        assertEquals(existing, service.refund(USER, ORDER_ID, 1000L, "reason", "k-canon"));
        assertThrows(PaymentExceptions.RefundNotAllowedException.class,
                () -> service.refund(USER, ORDER_ID, 900L, "reason", "k-canon"));
    }

    @Test
    void idempotencyKeyBoundToOriginalOrder() {
        Refund existing = new Refund(21L, "REF-1", USER, ORDER_ID + 1, PAYMENT_ID, 1000L,
                "reason", RefundStatus.SUCCEEDED, "k9", NOW, null, NOW, null);
        when(refunds.findByUserAndKey(USER, "k9")).thenReturn(existing);

        assertThrows(PaymentExceptions.RefundNotAllowedException.class,
                () -> service.refund(USER, ORDER_ID, null, "replay", "k9"));

        verify(payments, never()).lockById(anyLong());
        verify(orders, never()).lockById(anyLong());
    }

    @Test
    void duplicateKeyOnClaimReadsWinnerFromCurrentReadWithoutSideEffects() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 0L);
        Refund winner = refund("k5", 1000L);
        doThrow(new DuplicateKeyException("uk_pay_refunds_idem"))
                .when(refunds).insert(anyString(), anyLong(), anyLong(), anyLong(), anyLong(),
                        any(), anyString(), anyString(), any());
        when(refunds.findForShareByUserAndKey(USER, "k5")).thenReturn(winner);

        Refund result = service.refund(USER, ORDER_ID, null, "并发同键", "k5");

        assertEquals(winner, result);
        verify(refunds).findForShareByUserAndKey(USER, "k5");
        verify(payments, never()).addRefunded(anyLong(), anyLong(), any());
        verify(wallet, never()).postPaymentRefund(anyLong(), anyString(), anyLong(), anyLong(),
                anyString(), any());
        verify(wallet, never()).refundCreditsFromLot(anyLong(), anyLong(), anyString(), anyLong(), any());
        verify(orders, never()).markRefunded(anyLong());
        verify(refunds, never()).markSucceeded(anyLong(), any());
        verify(audit, never()).append(anyString(), anyLong(), anyString(), anyString(), anyLong(), anyString());
    }

    @Test
    void fulfilledRefundClawsCreditsWithCeil() {
        stubOrderAndPayment(OrderStatus.FULFILLED, 1000L, 0L);
        when(orders.item(ORDER_ID)).thenReturn(
                new OrderItem(1L, ORDER_ID, 1L, "sku", "name", 3L, 1, 1000L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(
                new CreditLot(1L, USER, ORDER_ID, 3, 1, 0, "ACTIVE", NOW));
        when(payments.addRefunded(eq(PAYMENT_ID), eq(666L), any())).thenReturn(1);
        when(refunds.findByUserAndKey(USER, "k6")).thenReturn(null, refund("k6", 666L));
        when(refunds.lastInsertId()).thenReturn(23L);
        when(refunds.markSucceeded(eq(23L), any())).thenReturn(1);

        Refund result = service.refund(USER, ORDER_ID, null, "履约后部分退", "k6");

        assertEquals(666L, result.amountCents());

        verify(wallet).refundCreditsFromLot(eq(USER), eq(ORDER_ID), anyString(), eq(2L), any());
        verify(orders, never()).markRefunded(anyLong());
    }

    private void stubOrderAndPayment(OrderStatus status, long amountCents, long paymentRefundedCents) {
        Order order = new Order(ORDER_ID, "ORD-1", USER, 1L, "{}", 1, amountCents, status, "o-1",
                NOW.minusMinutes(1), null, null, null, 0, NOW.minusMinutes(2), null, null);
        when(orders.getOwned(USER, ORDER_ID)).thenReturn(order);
        when(orders.lockById(ORDER_ID)).thenReturn(order);
        Payment payment = new Payment(PAYMENT_ID, "PAY-1", ORDER_ID, USER, amountCents,
                paymentRefundedCents, "MOCK", PaymentStatus.SUCCEEDED, "MOCK-TXN", "p-1",
                NOW.minusMinutes(1), null, 0, NOW.minusMinutes(2), null);
        when(payments.findSucceededByOrder(ORDER_ID)).thenReturn(payment);
        when(payments.findSucceededByOrderForShare(ORDER_ID)).thenReturn(payment);
        when(payments.lockById(PAYMENT_ID)).thenReturn(payment);
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(null);
    }

    private static Refund refund(String key, long amountCents) {
        return new Refund(21L, "REF-1", USER, ORDER_ID, PAYMENT_ID, amountCents, "reason",
                RefundStatus.SUCCEEDED, key, NOW, null, NOW, null);
    }
}
