package com.bookfriend.foundation.payment.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
import com.bookfriend.foundation.payment.refund.RefundChannelDispatcher;
import com.bookfriend.foundation.payment.refund.RefundMetrics;
import com.bookfriend.foundation.payment.refund.RefundSettlementService;
import com.bookfriend.foundation.payment.refund.RefundSettings;
import com.bookfriend.foundation.wallet.domain.CreditLot;
import com.bookfriend.foundation.wallet.service.WalletExceptions;
import com.bookfriend.foundation.wallet.service.WalletService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class RefundServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 1, 1, 12, 0);
    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final long USER = 5L;
    private static final long ORDER_ID = 10L;
    private static final long PAYMENT_ID = 7L;

    private RefundMapper refunds;
    private PaymentMapper payments;
    private OrderService orders;
    private WalletService wallet;
    private QuotaSettlementGuard quotaGuard;
    private LegacyHashPolicy legacyHashPolicy;
    private SimpleMeterRegistry registry;
    private RefundMetrics refundMetrics;
    private RefundSettlementService settlement;
    private RefundChannelDispatcher dispatcher;
    private PlatformTransactionManager transactionManager;
    private RefundService service;

    @BeforeEach
    void setUp() {
        refunds = mock(RefundMapper.class);
        payments = mock(PaymentMapper.class);
        orders = mock(OrderService.class);
        wallet = mock(WalletService.class);
        quotaGuard = userId -> false;
        legacyHashPolicy = new LegacyHashPolicy("2099-01-01T00:00:00");
        registry = new SimpleMeterRegistry();
        refundMetrics = new RefundMetrics(registry);
        settlement = mock(RefundSettlementService.class);
        dispatcher = mock(RefundChannelDispatcher.class);
        transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service = service(0L);
    }

    private RefundService service(long waitMs) {
        return new RefundService(refunds, payments, orders, wallet, quotaGuard, legacyHashPolicy,
                refundMetrics, settlement, dispatcher,
                new RefundSettings(2000L, 60000L, 30L, waitMs, 10, 50), transactionManager,
                CLOCK, 168);
    }

    @Test
    void partialRefundCreatesRequestedRowAndDispatchesOnce() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 0L);
        when(refunds.lastInsertId()).thenReturn(21L);
        when(dispatcher.dispatch(anyString())).thenAnswer(invocation ->
                refund((String) invocation.getArgument(0), RefundStatus.SUCCEEDED, 400L));

        Refund result = service.refund(USER, ORDER_ID, 400L, "部分退", "k1");

        assertEquals(RefundStatus.SUCCEEDED, result.status());
        assertEquals(400L, result.amountCents());
        ArgumentCaptor<String> refundNo = ArgumentCaptor.forClass(String.class);
        verify(refunds).insert(refundNo.capture(), eq(USER), eq(ORDER_ID), eq(PAYMENT_ID),
                eq(400L), eq("部分退"), eq("k1"), anyString(), eq(NOW));
        verify(dispatcher).dispatch(refundNo.getValue());
        verify(refunds, never()).findForShareByUserAndKey(anyLong(), anyString());
        verify(payments, never()).addRefunded(anyLong(), anyLong(), any());
        verify(wallet, never()).postPaymentRefund(anyLong(), anyString(), anyLong(), anyLong(),
                anyString(), any());
        verify(orders, never()).markRefunded(anyLong());
        verify(settlement, never()).applyRefundSuccess(anyString(), any(), any(), any());
        assertEquals(1.0, registry.counter("refund_state_total", "status", "REQUESTED").count());
    }

    @Test
    void orderAndPaymentLocksFollowUnifiedOrder() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 0L);
        when(refunds.lastInsertId()).thenReturn(21L);
        when(dispatcher.dispatch(anyString())).thenAnswer(invocation ->
                refund((String) invocation.getArgument(0), RefundStatus.SUCCEEDED, 400L));

        service.refund(USER, ORDER_ID, 400L, "顺序", "k-order");

        org.mockito.InOrder lockOrder = org.mockito.Mockito.inOrder(orders, payments, refunds,
                wallet);
        lockOrder.verify(orders).lockById(ORDER_ID);
        lockOrder.verify(payments).lockById(PAYMENT_ID);
        lockOrder.verify(wallet).lockAccount(USER);
        lockOrder.verify(wallet).lockLotByOrder(ORDER_ID);
        lockOrder.verify(refunds).findInFlightAmountsByPayment(PAYMENT_ID);
    }

    @Test
    void replayReturnsExistingForAllNewStatusesWithoutLocksOrDispatch() {
        for (RefundStatus status : List.of(RefundStatus.REQUESTED, RefundStatus.PROCESSING,
                RefundStatus.SUCCEEDED, RefundStatus.FAILED, RefundStatus.UNKNOWN)) {
            Refund existing = refundWithStatus("k-" + status, status, 1000L);
            when(refunds.findByUserAndKey(USER, "k-" + status)).thenReturn(existing);

            Refund result = service.refund(USER, ORDER_ID, null, "reason", "k-" + status);

            assertEquals(existing, result, status.name());
        }
        verify(payments, never()).lockById(anyLong());
        verify(payments, never()).findSucceededByOrderForShare(anyLong());
        verify(orders, never()).lockById(anyLong());
        verify(wallet, never()).lockAccount(anyLong());
        verify(dispatcher, never()).dispatch(anyString());
    }

    @Test
    void legacyNullHashReplayIsRejectedAfterGraceCutoff() {
        Refund existing = refundWithStatus("k-legacy", RefundStatus.SUCCEEDED, 1000L);
        when(refunds.findByUserAndKey(USER, "k-legacy")).thenReturn(existing);
        RefundService expiredPolicy = new RefundService(refunds, payments, orders, wallet,
                userId -> false, new LegacyHashPolicy("2026-01-01T00:00:00"), refundMetrics,
                settlement, dispatcher, new RefundSettings(2000L, 60000L, 30L, 0L, 10, 50),
                transactionManager, CLOCK, 168);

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
    void duplicateKeyOnInsertReplaysCommittedWinnerAfterRollback() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 0L);
        Refund winner = refundWithStatus("k5", RefundStatus.PROCESSING, 1000L);
        doThrow(new DuplicateKeyException("uk_pay_refunds_idem"))
                .when(refunds).insert(anyString(), anyLong(), anyLong(), anyLong(), anyLong(),
                        any(), anyString(), anyString(), any());
        when(refunds.findByUserAndKey(USER, "k5")).thenReturn(null, null, winner);

        Refund result = service.refund(USER, ORDER_ID, null, "并发同键", "k5");

        assertEquals(winner, result);
        verify(refunds, org.mockito.Mockito.times(3)).findByUserAndKey(USER, "k5");
        verify(refunds, never()).findForShareByUserAndKey(anyLong(), anyString());
        verify(dispatcher, never()).dispatch(anyString());
        verify(payments, never()).addRefunded(anyLong(), anyLong(), any());
        verify(wallet, never()).postPaymentRefund(anyLong(), anyString(), anyLong(), anyLong(),
                anyString(), any());
        verify(orders, never()).markRefunded(anyLong());
    }

    @Test
    void inFlightRefundsReduceAllowedAmount() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 0L);
        when(refunds.findInFlightAmountsByPayment(PAYMENT_ID)).thenReturn(List.of(600L));
        when(refunds.lastInsertId()).thenReturn(22L);
        when(dispatcher.dispatch(anyString())).thenAnswer(invocation ->
                refund((String) invocation.getArgument(0), RefundStatus.PROCESSING, 400L));

        Refund result = service.refund(USER, ORDER_ID, null, "在途", "k-inflight");

        assertEquals(400L, result.amountCents());
        ArgumentCaptor<Long> amount = ArgumentCaptor.forClass(Long.class);
        verify(refunds).insert(anyString(), eq(USER), eq(ORDER_ID), eq(PAYMENT_ID),
                amount.capture(), eq("在途"), eq("k-inflight"), anyString(), eq(NOW));
        assertEquals(400L, amount.getValue());
    }

    @Test
    void explicitAmountAboveInFlightAdjustedLimitIsRejected() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 0L);
        when(refunds.findInFlightAmountsByPayment(PAYMENT_ID)).thenReturn(List.of(250L, 350L));

        PaymentExceptions.RefundNotAllowedException error = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> service.refund(USER, ORDER_ID, 500L, "超额", "k-inflight-over"));

        assertEquals("超过可退上限", error.getMessage());
        verify(refunds, never()).insert(anyString(), anyLong(), anyLong(), anyLong(), anyLong(),
                any(), anyString(), anyString(), any());
        verify(dispatcher, never()).dispatch(anyString());
    }

    @Test
    void sameKeyRaceAfterOrderLockReplaysWinnerBeforePaymentValidation() {
        Order order = new Order(ORDER_ID, "ORD-1", USER, 1L, "{}", 1, 1000L, OrderStatus.PAID,
                "o-1", NOW.minusMinutes(1), null, null, null, 0, NOW.minusMinutes(2), null, null);
        Refund winner = new Refund(21L, "REF-win", USER, ORDER_ID, PAYMENT_ID, 1000L,
                "reason", RefundStatus.REQUESTED, "k-after-lock", null, null, NOW, null);
        when(orders.lockById(ORDER_ID)).thenReturn(order);
        when(refunds.findByUserAndKey(USER, "k-after-lock")).thenReturn(null, winner);

        Refund result = service.refund(USER, ORDER_ID, null, "reason", "k-after-lock");

        assertEquals(winner, result);
        verify(orders).lockById(ORDER_ID);
        verify(payments, never()).findSucceededByOrderForShare(anyLong());
        verify(payments, never()).lockById(anyLong());
        verify(wallet, never()).lockAccount(anyLong());
        verify(refunds, never()).insert(anyString(), anyLong(), anyLong(), anyLong(), anyLong(),
                any(), anyString(), anyString(), any());
        verify(dispatcher, never()).dispatch(anyString());
    }

    @Test
    void sameKeyRaceReplaysWinnerInsteadOfRejectingByInFlightLimit() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 0L);
        when(refunds.findInFlightAmountsByPayment(PAYMENT_ID)).thenReturn(List.of(1000L));
        Refund winner = new Refund(21L, "REF-win", USER, ORDER_ID, PAYMENT_ID, 1000L,
                "reason", RefundStatus.PROCESSING, "k-race", null, null, NOW, null);
        when(refunds.findByUserAndKey(USER, "k-race")).thenReturn(null, null, winner);

        Refund result = service.refund(USER, ORDER_ID, null, "reason", "k-race");

        assertEquals(winner, result);
        verify(refunds, org.mockito.Mockito.times(3)).findByUserAndKey(USER, "k-race");
        verify(refunds, never()).findForShareByUserAndKey(anyLong(), anyString());
        verify(refunds, never()).insert(anyString(), anyLong(), anyLong(), anyLong(), anyLong(),
                any(), anyString(), anyString(), any());
        verify(dispatcher, never()).dispatch(anyString());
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
    void fulfilledRefundAllowedMaxAccountsForInFlightRefunds() {
        stubOrderAndPayment(OrderStatus.FULFILLED, 1000L, 0L);
        when(orders.item(ORDER_ID)).thenReturn(
                new OrderItem(1L, ORDER_ID, 1L, "sku", "name", 3L, 1, 1000L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(
                new CreditLot(1L, USER, ORDER_ID, 3, 1, 0, "ACTIVE", NOW));
        when(refunds.findInFlightAmountsByPayment(PAYMENT_ID)).thenReturn(List.of(300L));
        when(refunds.lastInsertId()).thenReturn(23L);
        when(dispatcher.dispatch(anyString())).thenAnswer(invocation ->
                refund((String) invocation.getArgument(0), RefundStatus.PROCESSING, 366L));

        Refund result = service.refund(USER, ORDER_ID, null, "履约在途", "k-fulfilled-inflight");

        assertEquals(366L, result.amountCents());
        verify(refunds).insert(anyString(), eq(USER), eq(ORDER_ID), eq(PAYMENT_ID), eq(366L),
                eq("履约在途"), eq("k-fulfilled-inflight"), anyString(), eq(NOW));
    }

    @Test
    void fulfilledRefundRejectsMissingCreditLot() {
        stubOrderAndPayment(OrderStatus.FULFILLED, 1000L, 0L);
        when(orders.item(ORDER_ID)).thenReturn(
                new OrderItem(1L, ORDER_ID, 1L, "sku", "name", 3L, 1, 1000L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(null);

        assertThrows(WalletExceptions.RefundLotUsedException.class,
                () -> service.refund(USER, ORDER_ID, null, "无批次", "k-no-lot"));
        verify(payments, never()).addRefunded(anyLong(), anyLong(), any());
    }

    @Test
    void openReservationsBlockRefundBeforeInsert() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 0L);
        QuotaSettlementGuard blocked = userId -> true;
        RefundService blockedService = new RefundService(refunds, payments, orders, wallet,
                blocked, legacyHashPolicy, refundMetrics, settlement, dispatcher,
                new RefundSettings(2000L, 60000L, 30L, 0L, 10, 50), transactionManager, CLOCK,
                168);

        PaymentExceptions.RefundNotAllowedException error = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> blockedService.refund(USER, ORDER_ID, null, "守卫", "k-guard"));

        assertTrue(error.getMessage().contains("额度预留"));
        verify(refunds, never()).insert(anyString(), anyLong(), anyLong(), anyLong(), anyLong(),
                any(), anyString(), anyString(), any());
    }

    @Test
    void closedOrderIsRejected() {
        stubOrderAndPayment(OrderStatus.CLOSED, 1000L, 0L);

        PaymentExceptions.RefundNotAllowedException error = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> service.refund(USER, ORDER_ID, null, "关单", "k-closed"));

        assertEquals("订单状态不允许退款", error.getMessage());
        verify(refunds, never()).insert(anyString(), anyLong(), anyLong(), anyLong(), anyLong(),
                any(), anyString(), anyString(), any());
    }

    @Test
    void expiredRefundWindowIsRejected() {
        Order oldOrder = new Order(ORDER_ID, "ORD-1", USER, 1L, "{}", 1, 1000L,
                OrderStatus.PAID, "o-1", NOW.minusHours(200), null, null, null, 0,
                NOW.minusHours(201), null, null);
        Payment payment = payment(1000L, 0L);
        when(orders.lockById(ORDER_ID)).thenReturn(oldOrder);
        when(payments.findSucceededByOrderForShare(ORDER_ID)).thenReturn(payment);
        when(payments.lockById(PAYMENT_ID)).thenReturn(payment);

        PaymentExceptions.RefundNotAllowedException error = assertThrows(
                PaymentExceptions.RefundNotAllowedException.class,
                () -> service.refund(USER, ORDER_ID, null, "过期", "k-window"));

        assertEquals("已超过退款窗口", error.getMessage());
    }

    @Test
    void asyncChannelOutcomesAreReturnedWithoutThrowing() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 0L);
        when(refunds.lastInsertId()).thenReturn(21L, 22L, 23L);
        when(dispatcher.dispatch(anyString())).thenReturn(
                refund("REF-p", RefundStatus.PROCESSING, 400L),
                refund("REF-u", RefundStatus.UNKNOWN, 400L),
                refund("REF-f", RefundStatus.FAILED, 400L));

        assertEquals(RefundStatus.PROCESSING,
                service.refund(USER, ORDER_ID, 400L, "处理中", "k-proc").status());
        assertEquals(RefundStatus.UNKNOWN,
                service.refund(USER, ORDER_ID, 400L, "未知", "k-unknown").status());
        assertEquals(RefundStatus.FAILED,
                service.refund(USER, ORDER_ID, 400L, "失败", "k-failed").status());
        verify(dispatcher, org.mockito.Mockito.times(3)).dispatch(anyString());
    }

    @Test
    void dispatchFailureFallsBackToRequestedRowWithoutThrowing() {
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 0L);
        when(refunds.lastInsertId()).thenReturn(21L);
        when(dispatcher.dispatch(anyString())).thenThrow(new IllegalStateException("boom"));
        when(refunds.findByRefundNo(anyString())).thenAnswer(invocation ->
                refund((String) invocation.getArgument(0), RefundStatus.REQUESTED, 400L));

        Refund result = service.refund(USER, ORDER_ID, 400L, "派发异常", "k-dispatch-fail");

        assertEquals(RefundStatus.REQUESTED, result.status());
        assertEquals(1.0, registry.counter("refund_dispatch_failure_total").count());
    }

    @Test
    void refundWaitsForWorkerWhenClaimWasLost() {
        RefundService waitingService = service(500L);
        stubOrderAndPayment(OrderStatus.PAID, 1000L, 0L);
        when(refunds.lastInsertId()).thenReturn(21L);
        when(dispatcher.dispatch(anyString())).thenAnswer(invocation ->
                refund((String) invocation.getArgument(0), RefundStatus.REQUESTED, 400L));
        when(refunds.findByRefundNo(anyString())).thenAnswer(invocation -> {
            Refund requested = refund((String) invocation.getArgument(0), RefundStatus.REQUESTED,
                    400L);
            Refund succeeded = refund((String) invocation.getArgument(0), RefundStatus.SUCCEEDED,
                    400L);
            return requested;
        }).thenAnswer(invocation ->
                refund((String) invocation.getArgument(0), RefundStatus.SUCCEEDED, 400L));

        Refund result = waitingService.refund(USER, ORDER_ID, 400L, "等待", "k-wait");

        assertEquals(RefundStatus.SUCCEEDED, result.status());
    }

    @Test
    void lateRefundOnlyCreatesRequestedRowWithoutLedgerOrOrderSideEffects() {
        Order order = new Order(ORDER_ID, "ORD-1", USER, 1L, "{}", 1, 1000L,
                OrderStatus.CLOSED, "o-1", null, null, NOW.minusMinutes(2), null, 0,
                NOW.minusMinutes(3), null, null);
        Payment payment = payment(1000L, 0L);
        when(orders.lockById(ORDER_ID)).thenReturn(order);
        when(payments.lockById(PAYMENT_ID)).thenReturn(payment);
        when(refunds.lastInsertId()).thenReturn(31L);

        Refund result = service.requestLateRefund(order, payment, NOW);

        assertEquals(RefundStatus.REQUESTED, result.status());
        assertEquals(1000L, result.amountCents());
        assertEquals("LATE_PAYMENT_AUTO_REFUND", result.reason());
        assertEquals("late-refund:PAY-1", result.idempotencyKey());
        assertEquals(NOW, result.nextQueryAt());
        assertNull(result.channelRefundNo());
        assertEquals(0, result.attemptCount());
        verify(refunds).insert(anyString(), eq(USER), eq(ORDER_ID), eq(PAYMENT_ID), eq(1000L),
                eq("LATE_PAYMENT_AUTO_REFUND"), eq("late-refund:PAY-1"),
                eq(RequestFingerprint.of("late-refund", "PAY-1", 1000L)), eq(NOW));
        verify(payments, never()).addRefunded(anyLong(), anyLong(), any());
        verify(wallet, never()).postPaymentRefund(anyLong(), anyString(), anyLong(), anyLong(),
                anyString(), any());
        verify(refunds, never()).markSuccess(anyLong(), any(), any(), any(), any(), any());
        verify(orders, never()).markRefunded(anyLong());
        verify(dispatcher, never()).dispatch(anyString());
    }

    @Test
    void lateRefundReplayReturnsExistingAndRejectsHashMismatch() {
        Order order = new Order(ORDER_ID, "ORD-1", USER, 1L, "{}", 1, 1000L,
                OrderStatus.CLOSED, "o-1", null, null, NOW.minusMinutes(2), null, 0,
                NOW.minusMinutes(3), null, null);
        Payment payment = payment(1000L, 0L);
        when(orders.lockById(ORDER_ID)).thenReturn(order);
        when(payments.lockById(PAYMENT_ID)).thenReturn(payment);
        Refund existing = new Refund(31L, "REF-late", USER, ORDER_ID, PAYMENT_ID, 1000L,
                "LATE_PAYMENT_AUTO_REFUND", RefundStatus.SUCCEEDED, "late-refund:PAY-1", NOW,
                null, NOW, RequestFingerprint.of("late-refund", "PAY-1", 1000L));
        when(refunds.findByUserAndKey(USER, "late-refund:PAY-1")).thenReturn(existing);

        assertEquals(existing, service.requestLateRefund(order, payment, NOW));

        when(refunds.findByUserAndKey(USER, "late-refund:PAY-1")).thenReturn(
                new Refund(31L, "REF-late", USER, ORDER_ID, PAYMENT_ID, 1000L,
                        "LATE_PAYMENT_AUTO_REFUND", RefundStatus.REQUESTED,
                        "late-refund:PAY-1", null, null, NOW, "wrong-hash"));
        assertThrows(PaymentExceptions.RefundNotAllowedException.class,
                () -> service.requestLateRefund(order, payment, NOW));
        verify(refunds, never()).insert(anyString(), anyLong(), anyLong(), anyLong(), anyLong(),
                any(), anyString(), anyString(), any());
    }

    @Test
    void lateRefundRejectsMismatchedPaymentOrder() {
        Order order = new Order(ORDER_ID, "ORD-1", USER, 1L, "{}", 1, 1000L,
                OrderStatus.CLOSED, "o-1", null, null, NOW.minusMinutes(2), null, 0,
                NOW.minusMinutes(3), null, null);
        Payment payment = new Payment(PAYMENT_ID, "PAY-1", ORDER_ID + 5, USER, 1000L, 0L, "MOCK",
                PaymentStatus.SUCCEEDED, "MOCK-TXN", "p-1", NOW.minusMinutes(1), null, 0,
                NOW.minusMinutes(2), null);
        when(orders.lockById(ORDER_ID)).thenReturn(order);
        when(payments.lockById(PAYMENT_ID)).thenReturn(payment);

        assertThrows(PaymentExceptions.RefundNotAllowedException.class,
                () -> service.requestLateRefund(order, payment, NOW));
    }

    @Test
    void applyRefundSuccessDelegatesToSettlementService() {
        Refund expected = refund("REF-1", RefundStatus.SUCCEEDED, 400L);
        when(settlement.applyRefundSuccess(eq("REF-1"), eq("MREF-1"), eq(NOW), eq(NOW)))
                .thenReturn(expected);

        Refund result = service.applyRefundSuccess("REF-1", "MREF-1", NOW, NOW);

        assertEquals(expected, result);
        verify(settlement).applyRefundSuccess("REF-1", "MREF-1", NOW, NOW);
    }

    @Test
    void adminSearchNormalizesAllFiveStatuses() {
        when(refunds.countAdmin(any(), any(), any(), anyString(), any(), any())).thenReturn(0L);
        when(refunds.searchAdmin(any(), any(), any(), anyString(), any(), any(), eq(20), eq(0L)))
                .thenReturn(List.of());
        for (RefundStatus status : RefundStatus.values()) {
            var page = service.searchAdmin(null, null, null, status.name().toLowerCase(),
                    null, null, 0, 20);
            assertNotNull(page);
            verify(refunds).countAdmin(null, null, null, status.name(), null, null);
        }
        assertThrows(IllegalArgumentException.class,
                () -> service.searchAdmin(null, null, null, "BOGUS", null, null, 0, 20));
    }

    private void stubOrderAndPayment(OrderStatus status, long amountCents,
                                     long paymentRefundedCents) {
        Order order = new Order(ORDER_ID, "ORD-1", USER, 1L, "{}", 1, amountCents, status, "o-1",
                NOW.minusMinutes(1), status == OrderStatus.FULFILLED ? NOW.minusSeconds(30) : null,
                status == OrderStatus.CLOSED ? NOW.minusSeconds(30) : null, null, 0,
                NOW.minusMinutes(2), null, null);
        when(orders.lockById(ORDER_ID)).thenReturn(order);
        Payment payment = payment(amountCents, paymentRefundedCents);
        when(payments.findSucceededByOrderForShare(ORDER_ID)).thenReturn(payment);
        when(payments.lockById(PAYMENT_ID)).thenReturn(payment);
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(null);
    }

    private static Payment payment(long amountCents, long refundedCents) {
        return new Payment(PAYMENT_ID, "PAY-1", ORDER_ID, USER, amountCents, refundedCents,
                "MOCK", PaymentStatus.SUCCEEDED, "MOCK-TXN", "p-1", NOW.minusMinutes(1), null, 0,
                NOW.minusMinutes(2), null);
    }

    private static Refund refund(String refundNo, RefundStatus status, long amountCents) {
        return new Refund(21L, refundNo, USER, ORDER_ID, PAYMENT_ID, amountCents, "reason",
                status, "k", null, null, NOW, null);
    }

    private static Refund refundWithStatus(String key, RefundStatus status, long amountCents) {
        return new Refund(21L, "REF-1", USER, ORDER_ID, PAYMENT_ID, amountCents, "reason",
                status, key, null, null, NOW, null);
    }
}
