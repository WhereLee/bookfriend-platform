package com.bookfriend.foundation.payment.refund;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.payment.channel.ChannelRefund;
import com.bookfriend.foundation.payment.channel.CreateRefundCommand;
import com.bookfriend.foundation.payment.channel.PaymentChannelClient;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
import com.bookfriend.foundation.payment.domain.Payment;
import com.bookfriend.foundation.payment.domain.PaymentStatus;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.persistence.PaymentMapper;
import com.bookfriend.foundation.payment.persistence.RefundMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class RefundChannelDispatcherTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 1, 1, 12, 0);
    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final long USER = 5L;
    private static final long ORDER_ID = 10L;
    private static final long PAYMENT_ID = 7L;
    private static final long REFUND_ID = 21L;
    private static final String REFUND_NO = "REF-1";

    private RefundMapper refunds;
    private PaymentMapper payments;
    private PaymentChannelClient channel;
    private RefundAttemptMapper attempts;
    private RefundSuccessApplier applier;
    private SimpleMeterRegistry registry;
    private RefundSettings settings;
    private RefundChannelDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        refunds = mock(RefundMapper.class);
        payments = mock(PaymentMapper.class);
        channel = mock(PaymentChannelClient.class);
        attempts = mock(RefundAttemptMapper.class);
        applier = mock(RefundSuccessApplier.class);
        registry = new SimpleMeterRegistry();
        settings = new RefundSettings(2000L, 60000L, 30L, 0L, 10, 50);
        RefundChannelSupport support = new RefundChannelSupport(refunds, attempts, applier,
                new RefundMetrics(registry), settings, CLOCK);
        dispatcher = new RefundChannelDispatcher(refunds, payments, channel, support, settings);
    }

    @Test
    void createProcessingPersistsProcessingWithNextQueryInterval() {
        Refund requested = refund(RefundStatus.REQUESTED, null, 0);
        Refund processing = refund(RefundStatus.PROCESSING, "MREF-1", 1);
        stubClaimed();
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(requested, processing);
        when(payments.findById(PAYMENT_ID)).thenReturn(payment("MPAY-1"));
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(channel.createRefund(any())).thenReturn(channelRefund("PROCESSING"));
        when(refunds.markProcessing(eq(REFUND_NO), anyString(), eq("MREF-1"), eq("PROCESSING"),
                eq(NOW), eq(NOW.plusSeconds(2)), eq(1), eq(NOW))).thenReturn(1);

        Refund result = dispatcher.dispatch(REFUND_NO);

        assertEquals(RefundStatus.PROCESSING, result.status());
        verify(channel).createRefund(new CreateRefundCommand(REFUND_NO, "MPAY-1", 400L, "reason"));
        verify(attempts).insert(eq(REFUND_NO), eq(1), anyString(), eq("CREATE"),
                eq("PROCESSING"), isNull(), anyLong(), contains("status=PROCESSING"), eq(NOW));
        verify(refunds).markProcessing(eq(REFUND_NO), anyString(), eq("MREF-1"),
                eq("PROCESSING"), eq(NOW), eq(NOW.plusSeconds(2)), eq(1), eq(NOW));
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "create",
                "result", "PROCESSING").count());
        assertEquals(1.0, registry.counter("refund_state_total", "status", "PROCESSING").count());
        verify(applier, never()).applyRefundSuccess(anyString(), any(), any(), any());
    }

    @Test
    void createTimeoutMarksUnknownWithBackoffAndNeverApplies() {
        Refund requested = refund(RefundStatus.REQUESTED, null, 0);
        Refund unknown = refund(RefundStatus.UNKNOWN, null, 1);
        stubClaimed();
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(requested, unknown);
        when(payments.findById(PAYMENT_ID)).thenReturn(payment("MPAY-1"));
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(channel.createRefund(any())).thenThrow(
                new PaymentChannelException(PaymentChannelException.Kind.TIMEOUT,
                        "支付渠道调用超时", 0));
        ArgumentCaptor<LocalDateTime> nextQuery = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> requestedAt = ArgumentCaptor.forClass(LocalDateTime.class);
        when(refunds.markUnknownForDispatch(eq(REFUND_NO), anyString(), contains("TIMEOUT"),
                eq("UNKNOWN"), isNull(), requestedAt.capture(), nextQuery.capture(), eq(1),
                eq(NOW))).thenReturn(1);

        Refund result = dispatcher.dispatch(REFUND_NO);

        assertEquals(RefundStatus.UNKNOWN, result.status());
        assertEquals(NOW.plusSeconds(2), nextQuery.getValue());
        assertEquals(NOW, requestedAt.getValue());
        verify(attempts).insert(eq(REFUND_NO), eq(1), anyString(), eq("CREATE"), eq("TIMEOUT"),
                contains("支付渠道调用超时"), anyLong(), isNull(), eq(NOW));
        verify(applier, never()).applyRefundSuccess(anyString(), any(), any(), any());
        verify(refunds, never()).markFailed(anyString(), anyString(), any(), any(), any(), any(),
                any(), anyInt(), any());
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "create",
                "result", "TIMEOUT").count());
        assertEquals(1.0, registry.counter("refund_state_total", "status", "UNKNOWN").count());
        assertEquals(1.0, registry.counter("refund_unknown_total").count());
    }

    @Test
    void createCircuitOpenMapsToUnknownWithoutApplying() {
        Refund requested = refund(RefundStatus.REQUESTED, null, 0);
        Refund unknown = refund(RefundStatus.UNKNOWN, null, 1);
        stubClaimed();
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(requested, unknown);
        when(payments.findById(PAYMENT_ID)).thenReturn(payment("MPAY-1"));
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(channel.createRefund(any())).thenThrow(
                new PaymentChannelException(PaymentChannelException.Kind.CIRCUIT_OPEN,
                        "支付渠道熔断中，请稍后重试", 0));
        when(refunds.markUnknownForDispatch(eq(REFUND_NO), anyString(),
                contains("CIRCUIT_OPEN"), eq("UNKNOWN"), isNull(), eq(NOW), eq(NOW.plusSeconds(2)),
                eq(1), eq(NOW))).thenReturn(1);

        Refund result = dispatcher.dispatch(REFUND_NO);

        assertEquals(RefundStatus.UNKNOWN, result.status());
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "create",
                "result", "CIRCUIT_OPEN").count());
        assertEquals(1.0, registry.counter("refund_unknown_total").count());
    }

    @Test
    void createRejectedMarksFailedWithoutLedgerSideEffects() {
        Refund requested = refund(RefundStatus.REQUESTED, null, 0);
        Refund failed = refund(RefundStatus.FAILED, null, 1);
        stubClaimed();
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(requested, failed);
        when(payments.findById(PAYMENT_ID)).thenReturn(payment("MPAY-1"));
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(channel.createRefund(any())).thenThrow(
                new PaymentChannelException(PaymentChannelException.Kind.REJECTED,
                        "支付渠道拒绝请求 status=409", 409));
        when(refunds.markFailed(eq(REFUND_NO), anyString(), isNull(), eq("REJECTED"),
                contains("REJECTED"), contains("REJECTED"), isNull(), eq(1), eq(NOW)))
                .thenReturn(1);

        Refund result = dispatcher.dispatch(REFUND_NO);

        assertEquals(RefundStatus.FAILED, result.status());
        verify(applier, never()).applyRefundSuccess(anyString(), any(), any(), any());
        verify(refunds, never()).markUnknownForDispatch(anyString(), anyString(), any(), any(),
                any(), any(), any(), anyInt(), any());
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "create",
                "result", "REJECTED").count());
        assertEquals(1.0, registry.counter("refund_state_total", "status", "FAILED").count());
        assertEquals(0L, registry.counter("refund_unknown_total").count());
    }

    @Test
    void createSucceededAppliesSettlementSynchronously() {
        Refund requested = refund(RefundStatus.REQUESTED, null, 0);
        Refund settled = refund(RefundStatus.SUCCEEDED, "MREF-1", 1);
        stubClaimed();
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(requested);
        when(payments.findById(PAYMENT_ID)).thenReturn(payment("MPAY-1"));
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        ChannelRefund response = new ChannelRefund("MREF-1", REFUND_NO, "MPAY-1", 400L,
                "SUCCEEDED", null, NOW.minusSeconds(1), NOW, NOW);
        when(channel.createRefund(any())).thenReturn(response);
        when(applier.applyRefundSuccess(REFUND_NO, "MREF-1", NOW.minusSeconds(1), NOW))
                .thenReturn(settled);

        Refund result = dispatcher.dispatch(REFUND_NO);

        assertEquals(RefundStatus.SUCCEEDED, result.status());
        verify(applier).applyRefundSuccess(REFUND_NO, "MREF-1", NOW.minusSeconds(1), NOW);
        verify(attempts).insert(eq(REFUND_NO), eq(1), anyString(), eq("CREATE"), eq("SUCCESS"),
                isNull(), anyLong(), contains("status=SUCCEEDED"), eq(NOW));
        verify(refunds, never()).markProcessing(anyString(), anyString(), any(), any(), any(),
                any(), anyInt(), any());
        verify(refunds, never()).markFailed(anyString(), anyString(), any(), any(), any(), any(),
                any(), anyInt(), any());
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "create",
                "result", "SUCCESS").count());
    }

    @Test
    void missingChannelPaymentNoMarksUnknownForFiveSecondsWithoutChannelCall() {
        Refund requested = refund(RefundStatus.REQUESTED, null, 0);
        Refund unknown = refund(RefundStatus.UNKNOWN, null, 0);
        stubClaimed();
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(requested, unknown);
        when(payments.findById(PAYMENT_ID)).thenReturn(payment(null));
        when(refunds.markUnknownForDispatch(eq(REFUND_NO), anyString(),
                eq("CHANNEL_PAYMENT_NO_MISSING"), eq("UNKNOWN"), isNull(), isNull(),
                eq(NOW.plusSeconds(5)), eq(0), eq(NOW))).thenReturn(1);

        Refund result = dispatcher.dispatch(REFUND_NO);

        assertEquals(RefundStatus.UNKNOWN, result.status());
        verifyNoInteractions(channel);
        verifyNoInteractions(attempts);
        verify(applier, never()).applyRefundSuccess(anyString(), any(), any(), any());
        assertEquals(1.0, registry.counter("refund_unknown_total").count());
        assertEquals(1.0, registry.counter("refund_state_total", "status", "UNKNOWN").count());
    }

    @Test
    void unknownWithoutChannelRefundNoLookupNotFoundThenCreatesWithSameMerchantRefundNo() {
        Refund unknown = refund(RefundStatus.UNKNOWN, null, 0);
        Refund processing = refund(RefundStatus.PROCESSING, "MREF-1", 2);
        stubClaimed();
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(unknown, unknown, processing);
        when(payments.findById(PAYMENT_ID)).thenReturn(payment("MPAY-1"));
        when(channel.queryRefundByMerchantNo(REFUND_NO)).thenReturn(null);
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0, 1);
        when(channel.createRefund(any())).thenReturn(channelRefund("PROCESSING"));
        when(refunds.markProcessing(eq(REFUND_NO), anyString(), eq("MREF-1"), eq("PROCESSING"),
                eq(NOW), eq(NOW.plusSeconds(2)), eq(2), eq(NOW))).thenReturn(1);

        Refund result = dispatcher.dispatch(REFUND_NO);

        assertEquals(RefundStatus.PROCESSING, result.status());
        verify(channel).queryRefundByMerchantNo(REFUND_NO);
        verify(channel).createRefund(new CreateRefundCommand(REFUND_NO, "MPAY-1", 400L, "reason"));
        verify(attempts).insert(eq(REFUND_NO), eq(1), anyString(), eq("QUERY"), eq("UNKNOWN"),
                eq("CHANNEL_REFUND_NOT_FOUND"), anyLong(), eq("not_found"), eq(NOW));
        verify(attempts).insert(eq(REFUND_NO), eq(2), anyString(), eq("CREATE"),
                eq("PROCESSING"), isNull(), anyLong(), contains("status=PROCESSING"), eq(NOW));
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "query",
                "result", "UNKNOWN").count());
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "create",
                "result", "PROCESSING").count());
        assertEquals(0L, registry.counter("refund_unknown_total").count());
    }

    @Test
    void unknownWithoutChannelRefundNoAdoptsLookupResult() {
        Refund unknown = refund(RefundStatus.UNKNOWN, null, 0);
        Refund settled = refund(RefundStatus.SUCCEEDED, "MREF-9", 1);
        stubClaimed();
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(unknown);
        when(payments.findById(PAYMENT_ID)).thenReturn(payment("MPAY-1"));
        ChannelRefund response = new ChannelRefund("MREF-9", REFUND_NO, "MPAY-1", 400L,
                "SUCCEEDED", null, NOW, NOW, NOW);
        when(channel.queryRefundByMerchantNo(REFUND_NO)).thenReturn(response);
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(applier.applyRefundSuccess(REFUND_NO, "MREF-9", NOW, NOW)).thenReturn(settled);

        Refund result = dispatcher.dispatch(REFUND_NO);

        assertEquals(RefundStatus.SUCCEEDED, result.status());
        verify(channel, never()).createRefund(any());
        verify(attempts).insert(eq(REFUND_NO), eq(1), anyString(), eq("QUERY"), eq("SUCCESS"),
                isNull(), anyLong(), contains("status=SUCCEEDED"), eq(NOW));
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "query",
                "result", "SUCCESS").count());
    }

    @Test
    void lookupTimeoutRetriesUnknownWithoutCreateAndDoesNotDoubleCountUnknown() {
        Refund unknown = refund(RefundStatus.UNKNOWN, null, 0);
        stubClaimed();
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(unknown, unknown);
        when(payments.findById(PAYMENT_ID)).thenReturn(payment("MPAY-1"));
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(channel.queryRefundByMerchantNo(REFUND_NO)).thenThrow(
                new PaymentChannelException(PaymentChannelException.Kind.UNAVAILABLE, "不可用", 0));
        when(refunds.markUnknownForDispatch(eq(REFUND_NO), anyString(),
                contains("UNAVAILABLE"), eq("UNKNOWN"), isNull(), isNull(), eq(NOW.plusSeconds(2)),
                eq(1), eq(NOW))).thenReturn(1);

        Refund result = dispatcher.dispatch(REFUND_NO);

        assertEquals(RefundStatus.UNKNOWN, result.status());
        verify(channel, never()).createRefund(any());
        verify(attempts).insert(eq(REFUND_NO), eq(1), anyString(), eq("QUERY"),
                eq("UNAVAILABLE"), contains("不可用"), anyLong(), isNull(), eq(NOW));
        verify(refunds).markUnknownForDispatch(eq(REFUND_NO), anyString(), contains("UNAVAILABLE"),
                eq("UNKNOWN"), isNull(), isNull(), eq(NOW.plusSeconds(2)), eq(1), eq(NOW));
        assertEquals(0L, registry.counter("refund_unknown_total").count());
        assertEquals(0L, registry.counter("refund_state_total", "status", "UNKNOWN").count());
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "query",
                "result", "UNAVAILABLE").count());
    }

    @Test
    void claimLostReturnsCurrentWithoutChannelCall() {
        when(refunds.claimForDispatch(eq(REFUND_NO), anyString(), any(), any())).thenReturn(0);
        Refund requested = refund(RefundStatus.REQUESTED, null, 0);
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(requested);

        Refund result = dispatcher.dispatch(REFUND_NO);

        assertEquals(RefundStatus.REQUESTED, result.status());
        verifyNoInteractions(channel);
        verifyNoInteractions(payments);
        verifyNoInteractions(attempts);
        verifyNoInteractions(applier);
    }

    @Test
    void unknownWithChannelRefundNoIsLeftToQueryWorker() {
        when(refunds.claimForDispatch(eq(REFUND_NO), anyString(), any(), any())).thenReturn(0);
        Refund unknown = refund(RefundStatus.UNKNOWN, "MREF-1", 1);
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(unknown);

        Refund result = dispatcher.dispatch(REFUND_NO);

        assertEquals(RefundStatus.UNKNOWN, result.status());
        verifyNoInteractions(channel);
    }

    @Test
    void applyFailurePersistsChannelSuccessForQueryRecovery() {
        Refund requested = refund(RefundStatus.REQUESTED, null, 0);
        Refund pending = refund(RefundStatus.PROCESSING, "MREF-1", 1);
        stubClaimed();
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(requested, pending);
        when(payments.findById(PAYMENT_ID)).thenReturn(payment("MPAY-1"));
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        ChannelRefund response = new ChannelRefund("MREF-1", REFUND_NO, "MPAY-1", 400L,
                "SUCCEEDED", null, NOW.minusSeconds(1), NOW, NOW);
        when(channel.createRefund(any())).thenReturn(response);
        when(applier.applyRefundSuccess(REFUND_NO, "MREF-1", NOW.minusSeconds(1), NOW))
                .thenThrow(new IllegalStateException("boom"));
        when(refunds.markChannelSuccessPending(eq(REFUND_NO), eq("MREF-1"),
                eq(NOW.minusSeconds(1)), contains("APPLY_FAILED"), eq(NOW.plusSeconds(2)), eq(1),
                eq(NOW))).thenReturn(1);

        Refund result = dispatcher.dispatch(REFUND_NO);

        assertEquals(RefundStatus.PROCESSING, result.status());
        verify(refunds).markChannelSuccessPending(eq(REFUND_NO), eq("MREF-1"),
                eq(NOW.minusSeconds(1)), contains("APPLY_FAILED"), eq(NOW.plusSeconds(2)), eq(1),
                eq(NOW));
        verify(refunds, never()).markSuccess(anyLong(), any(), any(), any(), any(), any());
        assertEquals(1.0, registry.counter("refund_apply_failure_total").count());
        assertEquals(0L, registry.counter("refund_lease_lost_total").count());
    }

    @Test
    void dispatchOnceClaimsCandidatesAndSkipsLostLeases() {
        Refund requested = refund(RefundStatus.REQUESTED, null, 0);
        Refund processing = refund(RefundStatus.PROCESSING, "MREF-1", 1);
        when(refunds.findDispatchCandidateRefundNos(NOW, 50))
                .thenReturn(List.of(REFUND_NO, "REF-2"));
        when(refunds.claimForDispatch(eq(REFUND_NO), anyString(), any(), any())).thenReturn(1);
        when(refunds.claimForDispatch(eq("REF-2"), anyString(), any(), any())).thenReturn(0);
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(requested, processing);
        when(payments.findById(PAYMENT_ID)).thenReturn(payment("MPAY-1"));
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(channel.createRefund(any())).thenReturn(channelRefund("PROCESSING"));
        when(refunds.markProcessing(eq(REFUND_NO), anyString(), eq("MREF-1"), eq("PROCESSING"),
                eq(NOW), eq(NOW.plusSeconds(2)), eq(1), eq(NOW))).thenReturn(1);

        int processed = dispatcher.dispatchOnce();

        assertEquals(1, processed);
        verify(channel).createRefund(new CreateRefundCommand(REFUND_NO, "MPAY-1", 400L, "reason"));
    }

    private void stubClaimed() {
        when(refunds.claimForDispatch(eq(REFUND_NO), anyString(), any(), any())).thenReturn(1);
    }

    private static Refund refund(RefundStatus status, String channelRefundNo, int attemptCount) {
        return new Refund(REFUND_ID, REFUND_NO, USER, ORDER_ID, PAYMENT_ID, 400L, "reason", status,
                "k1", status == RefundStatus.SUCCEEDED ? NOW : null, null, NOW.minusMinutes(1),
                null, channelRefundNo, null, attemptCount, null, null, null, null, null, null);
    }

    private static Payment payment(String channelPaymentNo) {
        return new Payment(PAYMENT_ID, "PAY-1", ORDER_ID, USER, 1000L, 0L, "MOCK",
                PaymentStatus.SUCCEEDED, "TXN", "p-1", NOW.minusMinutes(1), null, 0,
                NOW.minusMinutes(2), null, channelPaymentNo, null, null, null, null);
    }

    private static ChannelRefund channelRefund(String status) {
        return new ChannelRefund("MREF-1", REFUND_NO, "MPAY-1", 400L, status, null, NOW, NOW, NOW);
    }
}
