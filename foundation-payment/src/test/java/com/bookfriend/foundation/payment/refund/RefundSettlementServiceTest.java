package com.bookfriend.foundation.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.common.outbox.OutboxWriter;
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
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import com.bookfriend.foundation.wallet.domain.CreditLot;
import com.bookfriend.foundation.wallet.domain.WalletAccount;
import com.bookfriend.foundation.wallet.service.WalletService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class RefundSettlementServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 1, 1, 12, 0);
    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final long USER = 5L;
    private static final long ORDER_ID = 10L;
    private static final long PAYMENT_ID = 7L;
    private static final long REFUND_ID = 21L;
    private static final String REFUND_NO = "REF-1";
    private static final String CHANNEL_REFUND_NO = "MREF-1";
    private static final String LATE_REASON = "LATE_PAYMENT_AUTO_REFUND";

    private RefundMapper refunds;
    private PaymentMapper payments;
    private OrderService orders;
    private WalletService wallet;
    private AuditService audit;
    private OutboxWriter outbox;
    private SimpleMeterRegistry registry;
    private RefundMetrics metrics;
    private RefundSettlementService service;

    @BeforeEach
    void setUp() {
        refunds = mock(RefundMapper.class);
        payments = mock(PaymentMapper.class);
        orders = mock(OrderService.class);
        wallet = mock(WalletService.class);
        audit = mock(AuditService.class);
        outbox = mock(OutboxWriter.class);
        registry = new SimpleMeterRegistry();
        metrics = new RefundMetrics(registry);
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service = new RefundSettlementService(refunds, payments, orders, wallet, audit, outbox,
                metrics, transactionManager, CLOCK);
    }

    @Test
    void partialRefundOnPaidOrderRecordsLedgerWithoutMarkingOrderRefunded() {
        Refund refund = refund(RefundStatus.PROCESSING, 400L, "部分退", null);
        stubApply(refund, refund(RefundStatus.SUCCEEDED, 400L, "部分退", null));
        stubOrder(order(OrderStatus.PAID, 1000L, NOW.minusMinutes(1), null));
        Payment payment = payment(PAYMENT_ID, 1000L, 0L);
        stubPayment(payment, payment);
        when(wallet.lockAccount(USER)).thenReturn(account(0L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(null);
        when(payments.addRefunded(PAYMENT_ID, 400L, NOW)).thenReturn(1);
        when(refunds.markSuccess(eq(REFUND_ID), eq(CHANNEL_REFUND_NO), eq(NOW), eq(NOW), isNull(),
                eq(NOW))).thenReturn(1);

        Refund result = service.applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, null, NOW);

        assertEquals(RefundStatus.SUCCEEDED, result.status());
        InOrder lockOrder = inOrder(orders, payments, refunds, wallet);
        lockOrder.verify(orders).lockById(ORDER_ID);
        lockOrder.verify(payments).lockById(PAYMENT_ID);
        lockOrder.verify(refunds).lockByRefundNo(REFUND_NO);
        lockOrder.verify(wallet).lockAccount(USER);
        lockOrder.verify(wallet).lockLotByOrder(ORDER_ID);
        verify(payments).addRefunded(PAYMENT_ID, 400L, NOW);
        verify(wallet).postPaymentRefund(USER, REFUND_NO, ORDER_ID, 400L, "refund:" + REFUND_NO,
                NOW);
        verify(wallet, never()).refundCreditsFromLot(anyLong(), anyLong(), anyString(), anyLong(),
                any());
        verify(orders, never()).markRefunded(anyLong());
        verify(outbox).append(eq("refund"), eq(REFUND_ID), eq("refund.succeeded"),
                contains("\"refundNo\":\"REF-1\""), eq(NOW));
        verify(audit).append(eq("USER"), eq(USER), eq("ORDER_REFUND"), eq("order"),
                eq(ORDER_ID), contains("\"amount_cents\":400"));
        assertEquals(1.0, registry.counter("refund_state_total", "status", "SUCCEEDED").count());
        assertEquals(0L, registry.counter("refund_claw_insufficient_total").count());
    }

    @Test
    void fullRefundOfFulfilledOrderClawsAllCreditsAndMarksOrderRefunded() {
        Refund refund = refund(RefundStatus.PROCESSING, 1000L, "退清", null);
        stubApply(refund, refund(RefundStatus.SUCCEEDED, 1000L, "退清", null));
        stubOrder(order(OrderStatus.FULFILLED, 1000L, NOW.minusMinutes(1), NOW.minusSeconds(30)));
        Payment payment = payment(PAYMENT_ID, 1000L, 0L);
        stubPayment(payment, payment);
        when(orders.item(ORDER_ID)).thenReturn(
                new OrderItem(1L, ORDER_ID, 1L, "sku", "name", 3L, 1, 1000L));
        when(wallet.lockAccount(USER)).thenReturn(account(3L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(lot(3L, 0L, 0L));
        when(payments.addRefunded(PAYMENT_ID, 1000L, NOW)).thenReturn(1);
        when(refunds.markSuccess(eq(REFUND_ID), eq(CHANNEL_REFUND_NO), eq(NOW), eq(NOW), isNull(),
                eq(NOW))).thenReturn(1);

        Refund result = service.applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, null, NOW);

        assertEquals(RefundStatus.SUCCEEDED, result.status());
        verify(wallet).refundCreditsFromLot(USER, ORDER_ID, REFUND_NO, 3L, NOW);
        verify(orders).markRefunded(ORDER_ID);
        verify(audit).append(eq("USER"), eq(USER), eq("ORDER_REFUND"), eq("order"),
                eq(ORDER_ID), contains("\"claw_credits\":3"));
        assertEquals(0L, registry.counter("refund_claw_insufficient_total").count());
    }

    @Test
    void partialRefundOnFulfilledOrderClawsCeilTarget() {
        Refund refund = refund(RefundStatus.PROCESSING, 400L, "部分", null);
        stubApply(refund, refund(RefundStatus.SUCCEEDED, 400L, "部分", null));
        stubOrder(order(OrderStatus.FULFILLED, 1000L, NOW.minusMinutes(1), NOW.minusSeconds(30)));
        Payment payment = payment(PAYMENT_ID, 1000L, 0L);
        stubPayment(payment, payment);
        when(orders.item(ORDER_ID)).thenReturn(
                new OrderItem(1L, ORDER_ID, 1L, "sku", "name", 3L, 1, 1000L));
        when(wallet.lockAccount(USER)).thenReturn(account(2L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(lot(3L, 1L, 0L));
        when(payments.addRefunded(PAYMENT_ID, 400L, NOW)).thenReturn(1);
        when(refunds.markSuccess(eq(REFUND_ID), eq(CHANNEL_REFUND_NO), eq(NOW), eq(NOW), isNull(),
                eq(NOW))).thenReturn(1);

        service.applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, null, NOW);

        verify(wallet).refundCreditsFromLot(USER, ORDER_ID, REFUND_NO, 2L, NOW);
        verify(orders, never()).markRefunded(anyLong());
    }

    @Test
    void cumulativeSecondRefundClawsOnlyDeltaCredits() {
        Refund refund = refund(RefundStatus.PROCESSING, 334L, "尾款", null);
        stubApply(refund, refund(RefundStatus.SUCCEEDED, 334L, "尾款", null));
        stubOrder(order(OrderStatus.FULFILLED, 1000L, NOW.minusMinutes(1), NOW.minusSeconds(30)));
        Payment payment = payment(PAYMENT_ID, 1000L, 666L);
        stubPayment(payment, payment);
        when(orders.item(ORDER_ID)).thenReturn(
                new OrderItem(1L, ORDER_ID, 1L, "sku", "name", 3L, 1, 1000L));
        when(wallet.lockAccount(USER)).thenReturn(account(1L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(lot(3L, 0L, 2L));
        when(payments.addRefunded(PAYMENT_ID, 334L, NOW)).thenReturn(1);
        when(refunds.markSuccess(eq(REFUND_ID), eq(CHANNEL_REFUND_NO), eq(NOW), eq(NOW), isNull(),
                eq(NOW))).thenReturn(1);

        service.applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, null, NOW);

        verify(wallet).refundCreditsFromLot(USER, ORDER_ID, REFUND_NO, 1L, NOW);
        verify(orders).markRefunded(ORDER_ID);
    }

    @Test
    void clawShortfallStillSucceedsAndRecordsLastError() {
        Refund refund = refund(RefundStatus.PROCESSING, 1000L, "退清", null);
        stubApply(refund, refund(RefundStatus.SUCCEEDED, 1000L, "退清", null));
        stubOrder(order(OrderStatus.FULFILLED, 1000L, NOW.minusMinutes(1), NOW.minusSeconds(30)));
        Payment payment = payment(PAYMENT_ID, 1000L, 0L);
        stubPayment(payment, payment);
        when(orders.item(ORDER_ID)).thenReturn(
                new OrderItem(1L, ORDER_ID, 1L, "sku", "name", 3L, 1, 1000L));
        when(wallet.lockAccount(USER)).thenReturn(account(0L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(lot(3L, 3L, 0L));
        when(payments.addRefunded(PAYMENT_ID, 1000L, NOW)).thenReturn(1);
        ArgumentCaptor<String> lastError = ArgumentCaptor.forClass(String.class);
        when(refunds.markSuccess(eq(REFUND_ID), eq(CHANNEL_REFUND_NO), eq(NOW), eq(NOW),
                lastError.capture(), eq(NOW))).thenReturn(1);

        Refund result = service.applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, null, NOW);

        assertEquals(RefundStatus.SUCCEEDED, result.status());
        verify(wallet, never()).refundCreditsFromLot(anyLong(), anyLong(), anyString(), anyLong(),
                any());
        assertTrue(lastError.getValue().contains("CLAW_INSUFFICIENT"));
        verify(orders).markRefunded(ORDER_ID);
        verify(audit).append(eq("USER"), eq(USER), eq("ORDER_REFUND"), eq("order"),
                eq(ORDER_ID), contains("\"claw_shortfall\":3"));
        assertEquals(1.0, registry.counter("refund_claw_insufficient_total").count());
    }

    @Test
    void alreadySucceededRefundIsIdempotentWithoutSideEffects() {
        Refund refund = refund(RefundStatus.SUCCEEDED, 400L, "已成功", null);
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(refund);
        stubOrder(order(OrderStatus.PAID, 1000L, NOW.minusMinutes(1), null));
        Payment payment = payment(PAYMENT_ID, 1000L, 400L);
        stubPayment(payment, payment);
        when(refunds.lockByRefundNo(REFUND_NO)).thenReturn(refund);

        Refund result = service.applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, null, NOW);

        assertEquals(refund, result);
        verify(payments, never()).addRefunded(anyLong(), anyLong(), any());
        verify(wallet, never()).postPaymentRefund(anyLong(), anyString(), anyLong(), anyLong(),
                anyString(), any());
        verify(refunds, never()).markSuccess(anyLong(), any(), any(), any(), any(), any());
        verify(orders, never()).markRefunded(anyLong());
        verify(outbox, never()).append(anyString(), anyLong(), anyString(), anyString(), any());
        verify(audit, never()).append(anyString(), anyLong(), anyString(), anyString(), anyLong(),
                anyString());
        assertEquals(0L, registry.counter("refund_state_total", "status", "SUCCEEDED").count());
    }

    @Test
    void failedRefundConfirmedByChannelIsCorrectedToSucceeded() {
        Refund refund = refund(RefundStatus.FAILED, 400L, "失败后成功", "渠道临时失败");
        stubApply(refund, refund(RefundStatus.SUCCEEDED, 400L, "失败后成功", null));
        stubOrder(order(OrderStatus.PAID, 1000L, NOW.minusMinutes(1), null));
        Payment payment = payment(PAYMENT_ID, 1000L, 0L);
        stubPayment(payment, payment);
        when(wallet.lockAccount(USER)).thenReturn(account(0L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(null);
        when(payments.addRefunded(PAYMENT_ID, 400L, NOW)).thenReturn(1);
        ArgumentCaptor<String> lastError = ArgumentCaptor.forClass(String.class);
        when(refunds.markSuccess(eq(REFUND_ID), eq(CHANNEL_REFUND_NO), eq(NOW), eq(NOW),
                lastError.capture(), eq(NOW))).thenReturn(1);

        Refund result = service.applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, null, NOW);

        assertEquals(RefundStatus.SUCCEEDED, result.status());
        assertTrue(lastError.getValue().contains("CORRECTED_FROM_FAILED"));
        assertTrue(lastError.getValue().contains("渠道临时失败"));
        verify(payments).addRefunded(PAYMENT_ID, 400L, NOW);
        verify(wallet).postPaymentRefund(USER, REFUND_NO, ORDER_ID, 400L, "refund:" + REFUND_NO,
                NOW);
        verify(audit).append(eq("USER"), eq(USER), eq("ORDER_REFUND"), eq("order"),
                eq(ORDER_ID), contains("\"corrected_from_failed\":true"));
        assertEquals(1.0, registry.counter("refund_failed_to_succeeded_total").count());
        assertEquals(1.0, registry.counter("refund_state_total", "status", "SUCCEEDED").count());
    }

    @Test
    void overRefundConflictRollsBackWithoutGreenPathSideEffects() {
        Refund refund = refund(RefundStatus.PROCESSING, 400L, "超额", null);
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(refund);
        stubOrder(order(OrderStatus.PAID, 1000L, NOW.minusMinutes(1), null));
        Payment payment = payment(PAYMENT_ID, 1000L, 1000L);
        stubPayment(payment, payment);
        when(wallet.lockAccount(USER)).thenReturn(account(0L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(null);
        when(refunds.lockByRefundNo(REFUND_NO)).thenReturn(refund);
        when(payments.addRefunded(PAYMENT_ID, 400L, NOW)).thenReturn(0);

        assertThrows(PaymentExceptions.RefundConflictException.class,
                () -> service.applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, null, NOW));

        verify(wallet, never()).postPaymentRefund(anyLong(), anyString(), anyLong(), anyLong(),
                anyString(), any());
        verify(refunds, never()).markSuccess(anyLong(), any(), any(), any(), any(), any());
        verify(orders, never()).markRefunded(anyLong());
        verify(outbox, never()).append(anyString(), anyLong(), anyString(), anyString(), any());
        verify(audit, never()).append(anyString(), anyLong(), anyString(), anyString(), anyLong(),
                anyString());
        assertEquals(1.0, registry.counter("refund_over_refund_total").count());
    }

    @Test
    void lateRefundOnClosedOrderRecordsRefundWithoutMarkingOrderOrClawing() {
        Refund refund = refund(RefundStatus.REQUESTED, 1000L, LATE_REASON, null);
        stubApply(refund, refund(RefundStatus.SUCCEEDED, 1000L, LATE_REASON, null));
        stubOrder(order(OrderStatus.CLOSED, 1000L, null, null));
        Payment payment = payment(PAYMENT_ID, 1000L, 0L);
        stubPayment(payment, payment);
        when(wallet.lockAccount(USER)).thenReturn(account(0L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(null);
        when(payments.addRefunded(PAYMENT_ID, 1000L, NOW)).thenReturn(1);
        when(refunds.markSuccess(eq(REFUND_ID), eq(CHANNEL_REFUND_NO), eq(NOW), eq(NOW), isNull(),
                eq(NOW))).thenReturn(1);

        Refund result = service.applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, null, NOW);

        assertEquals(RefundStatus.SUCCEEDED, result.status());
        verify(payments).addRefunded(PAYMENT_ID, 1000L, NOW);
        verify(wallet).postPaymentRefund(USER, REFUND_NO, ORDER_ID, 1000L, "refund:" + REFUND_NO,
                NOW);
        verify(wallet, never()).refundCreditsFromLot(anyLong(), anyLong(), anyString(), anyLong(),
                any());
        verify(orders, never()).markRefunded(anyLong());
        verify(orders, never()).item(anyLong());
        verify(outbox).append(eq("refund"), eq(REFUND_ID), eq("refund.succeeded"), anyString(),
                eq(NOW));
    }

    @Test
    void lateRefundOnOrderPaidByAnotherPaymentDoesNotClawOrMarkRefunded() {
        Refund refund = refund(RefundStatus.REQUESTED, 1000L, LATE_REASON, null);
        stubApply(refund, refund(RefundStatus.SUCCEEDED, 1000L, LATE_REASON, null));
        stubOrder(order(OrderStatus.FULFILLED, 1000L, NOW.minusMinutes(1), NOW.minusSeconds(30)));
        Payment latePayment = payment(PAYMENT_ID, 1000L, 0L);
        Payment primaryPayment = payment(PAYMENT_ID + 1, 1000L, 0L);
        stubPayment(latePayment, primaryPayment);
        when(wallet.lockAccount(USER)).thenReturn(account(3L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(lot(3L, 0L, 0L));
        when(payments.addRefunded(PAYMENT_ID, 1000L, NOW)).thenReturn(1);
        when(refunds.markSuccess(eq(REFUND_ID), eq(CHANNEL_REFUND_NO), eq(NOW), eq(NOW), isNull(),
                eq(NOW))).thenReturn(1);

        Refund result = service.applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, null, NOW);

        assertEquals(RefundStatus.SUCCEEDED, result.status());
        verify(wallet, never()).refundCreditsFromLot(anyLong(), anyLong(), anyString(), anyLong(),
                any());
        verify(orders, never()).markRefunded(anyLong());
        verify(orders, never()).item(anyLong());
        verify(wallet).postPaymentRefund(USER, REFUND_NO, ORDER_ID, 1000L, "refund:" + REFUND_NO,
                NOW);
        verify(refunds).markSuccess(eq(REFUND_ID), eq(CHANNEL_REFUND_NO), eq(NOW), eq(NOW),
                isNull(), eq(NOW));
    }

    @Test
    void refundOnPaidOrderThatBecameFulfilledBeforeSettlementStillClaws() {
        Refund refund = refund(RefundStatus.PROCESSING, 400L, "先退后履约", null);
        stubApply(refund, refund(RefundStatus.SUCCEEDED, 400L, "先退后履约", null));
        stubOrder(order(OrderStatus.FULFILLED, 1000L, NOW.minusMinutes(1), NOW.minusSeconds(30)));
        Payment payment = payment(PAYMENT_ID, 1000L, 0L);
        stubPayment(payment, payment);
        when(orders.item(ORDER_ID)).thenReturn(
                new OrderItem(1L, ORDER_ID, 1L, "sku", "name", 3L, 1, 1000L));
        when(wallet.lockAccount(USER)).thenReturn(account(3L));
        when(wallet.lockLotByOrder(ORDER_ID)).thenReturn(lot(3L, 0L, 0L));
        when(payments.addRefunded(PAYMENT_ID, 400L, NOW)).thenReturn(1);
        when(refunds.markSuccess(eq(REFUND_ID), eq(CHANNEL_REFUND_NO), eq(NOW), eq(NOW), isNull(),
                eq(NOW))).thenReturn(1);

        service.applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, null, NOW);

        verify(wallet).refundCreditsFromLot(USER, ORDER_ID, REFUND_NO, 2L, NOW);
        verify(orders, never()).markRefunded(anyLong());
    }

    private void stubApply(Refund snapshot, Refund settled) {
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(snapshot, settled);
        when(refunds.lockByRefundNo(REFUND_NO)).thenReturn(snapshot);
    }

    private void stubOrder(Order order) {
        when(orders.lockById(ORDER_ID)).thenReturn(order);
    }

    private void stubPayment(Payment locked, Payment primary) {
        when(payments.lockById(PAYMENT_ID)).thenReturn(locked);
        when(payments.findSucceededByOrderForShare(ORDER_ID)).thenReturn(primary);
    }

    private static Order order(OrderStatus status, long amountCents, LocalDateTime paidAt,
                               LocalDateTime fulfilledAt) {
        return new Order(ORDER_ID, "ORD-1", USER, 1L, "{}", 1, amountCents, status, "o-1",
                paidAt, fulfilledAt, status == OrderStatus.CLOSED ? NOW.minusSeconds(60) : null,
                null, 0, NOW.minusMinutes(3), null, null);
    }

    private static Payment payment(long id, long amountCents, long refundedCents) {
        return new Payment(id, "PAY-" + id, ORDER_ID, USER, amountCents, refundedCents, "MOCK",
                PaymentStatus.SUCCEEDED, "TXN-" + id, "p-" + id, NOW.minusMinutes(1), null, 0,
                NOW.minusMinutes(2), null);
    }

    private static Refund refund(RefundStatus status, long amountCents, String reason,
                                 String failedReason) {
        return new Refund(REFUND_ID, REFUND_NO, USER, ORDER_ID, PAYMENT_ID, amountCents, reason,
                status, "k1", status == RefundStatus.SUCCEEDED ? NOW : null, failedReason,
                NOW.minusMinutes(1), null, CHANNEL_REFUND_NO, null, 0, null, null, null, null,
                NOW.minusMinutes(1), null);
    }

    private static CreditLot lot(long granted, long consumed, long refunded) {
        return new CreditLot(1L, USER, ORDER_ID, granted, consumed, refunded, "ACTIVE", NOW);
    }

    private static WalletAccount account(long available) {
        return new WalletAccount(1L, USER, available, 0, 0);
    }
}
