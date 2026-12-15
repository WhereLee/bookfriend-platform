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
import com.bookfriend.foundation.payment.channel.PaymentChannelClient;
import com.bookfriend.foundation.payment.channel.PaymentChannelException;
import com.bookfriend.foundation.payment.domain.Refund;
import com.bookfriend.foundation.payment.domain.RefundStatus;
import com.bookfriend.foundation.payment.persistence.RefundMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RefundChannelQueryWorkerTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 1, 1, 12, 0);
    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final long USER = 5L;
    private static final long ORDER_ID = 10L;
    private static final long PAYMENT_ID = 7L;
    private static final long REFUND_ID = 21L;
    private static final String REFUND_NO = "REF-1";
    private static final String CHANNEL_REFUND_NO = "MREF-1";

    private RefundMapper refunds;
    private PaymentChannelClient channel;
    private RefundAttemptMapper attempts;
    private RefundSuccessApplier applier;
    private SimpleMeterRegistry registry;
    private RefundMetrics metrics;
    private RefundChannelQueryWorker worker;

    @BeforeEach
    void setUp() {
        refunds = mock(RefundMapper.class);
        channel = mock(PaymentChannelClient.class);
        attempts = mock(RefundAttemptMapper.class);
        applier = mock(RefundSuccessApplier.class);
        registry = new SimpleMeterRegistry();
        metrics = new RefundMetrics(registry);
        RefundSettings settings = new RefundSettings(2000L, 60000L, 30L, 0L, 10, 50);
        RefundChannelSupport support = new RefundChannelSupport(refunds, attempts, applier, metrics,
                settings, CLOCK);
        worker = new RefundChannelQueryWorker(refunds, channel, support, metrics, settings);
        when(refunds.findQueryCandidateRefundNos(any(), anyInt())).thenReturn(List.of(REFUND_NO));
        when(refunds.claimForQuery(eq(REFUND_NO), anyString(), any(), any())).thenReturn(1);
        when(refunds.countUnknownAged(any())).thenReturn(0L);
    }

    @Test
    void pollOnceAppliesSuccessWhenChannelReportsSucceeded() {
        Refund processing = refund(RefundStatus.PROCESSING, 0);
        Refund settled = refund(RefundStatus.SUCCEEDED, 1);
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(processing);
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(channel.queryRefund(CHANNEL_REFUND_NO)).thenReturn(new ChannelRefund(CHANNEL_REFUND_NO,
                REFUND_NO, "MPAY-1", 400L, "SUCCEEDED", null, NOW.minusSeconds(1), NOW, NOW));
        when(applier.applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, NOW.minusSeconds(1), NOW))
                .thenReturn(settled);

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        verify(channel).queryRefund(CHANNEL_REFUND_NO);
        verify(attempts).insert(eq(REFUND_NO), eq(1), anyString(), eq("QUERY"), eq("SUCCESS"),
                isNull(), anyLong(), contains("status=SUCCEEDED"), eq(NOW));
        verify(applier).applyRefundSuccess(REFUND_NO, CHANNEL_REFUND_NO, NOW.minusSeconds(1), NOW);
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "query",
                "result", "SUCCESS").count());
        assertEquals(0.0, registry.get(RefundMetrics.UNKNOWN_AGED_GAUGE).gauge().value());
        verify(refunds, never()).markQueryRetry(anyString(), anyString(), any(), any(), any(),
                anyInt(), any());
    }

    @Test
    void queryProcessingKeepsStatusAndSchedulesNextQueryInterval() {
        Refund processing = refund(RefundStatus.PROCESSING, 0);
        Refund refreshed = refund(RefundStatus.PROCESSING, 1);
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(processing, refreshed);
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(channel.queryRefund(CHANNEL_REFUND_NO)).thenReturn(new ChannelRefund(CHANNEL_REFUND_NO,
                REFUND_NO, "MPAY-1", 400L, "PROCESSING", null, null, null, NOW));
        when(refunds.markProcessing(eq(REFUND_NO), anyString(), eq(CHANNEL_REFUND_NO),
                eq("PROCESSING"), isNull(), eq(NOW.plusSeconds(2)), eq(1), eq(NOW)))
                .thenReturn(1);

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        verify(refunds).markProcessing(eq(REFUND_NO), anyString(), eq(CHANNEL_REFUND_NO),
                eq("PROCESSING"), isNull(), eq(NOW.plusSeconds(2)), eq(1), eq(NOW));
        verify(attempts).insert(eq(REFUND_NO), eq(1), anyString(), eq("QUERY"), eq("PROCESSING"),
                isNull(), anyLong(), contains("status=PROCESSING"), eq(NOW));
        assertEquals(0L, registry.counter("refund_state_total", "status", "PROCESSING").count());
        verify(applier, never()).applyRefundSuccess(anyString(), any(), any(), any());
    }

    @Test
    void queryUnknownBecomesProcessingAndCountsStateTransition() {
        Refund unknown = refund(RefundStatus.UNKNOWN, 1);
        Refund refreshed = refund(RefundStatus.PROCESSING, 2);
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(unknown, refreshed);
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(1);
        when(channel.queryRefund(CHANNEL_REFUND_NO)).thenReturn(new ChannelRefund(CHANNEL_REFUND_NO,
                REFUND_NO, "MPAY-1", 400L, "PROCESSING", null, null, null, NOW));
        when(refunds.markProcessing(eq(REFUND_NO), anyString(), eq(CHANNEL_REFUND_NO),
                eq("PROCESSING"), isNull(), eq(NOW.plusSeconds(2)), eq(2), eq(NOW)))
                .thenReturn(1);

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        verify(refunds).markProcessing(eq(REFUND_NO), anyString(), eq(CHANNEL_REFUND_NO),
                eq("PROCESSING"), isNull(), eq(NOW.plusSeconds(2)), eq(2), eq(NOW));
        assertEquals(1.0, registry.counter("refund_state_total", "status", "PROCESSING").count());
    }

    @Test
    void queryFailedMarksFailedWithChannelReason() {
        Refund processing = refund(RefundStatus.PROCESSING, 0);
        Refund failed = refund(RefundStatus.FAILED, 1);
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(processing, failed);
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(channel.queryRefund(CHANNEL_REFUND_NO)).thenReturn(new ChannelRefund(CHANNEL_REFUND_NO,
                REFUND_NO, "MPAY-1", 400L, "FAILED", "渠道拒绝", NOW.minusSeconds(1), NOW, NOW));
        when(refunds.markFailed(eq(REFUND_NO), anyString(), eq(CHANNEL_REFUND_NO), eq("FAILED"),
                eq("渠道拒绝"), eq("渠道拒绝"), eq(NOW.minusSeconds(1)), eq(1), eq(NOW)))
                .thenReturn(1);

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        verify(refunds).markFailed(eq(REFUND_NO), anyString(), eq(CHANNEL_REFUND_NO),
                eq("FAILED"), eq("渠道拒绝"), eq("渠道拒绝"), eq(NOW.minusSeconds(1)), eq(1),
                eq(NOW));
        verify(attempts).insert(eq(REFUND_NO), eq(1), anyString(), eq("QUERY"), eq("FAILED"),
                eq("渠道拒绝"), anyLong(), contains("status=FAILED"), eq(NOW));
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "query",
                "result", "FAILED").count());
        assertEquals(1.0, registry.counter("refund_state_total", "status", "FAILED").count());
    }

    @Test
    void queryTimeoutBacksOffAndKeepsProcessingStatus() {
        Refund processing = refund(RefundStatus.PROCESSING, 0);
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(processing, processing);
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(channel.queryRefund(CHANNEL_REFUND_NO)).thenThrow(
                new PaymentChannelException(PaymentChannelException.Kind.TIMEOUT,
                        "支付渠道调用超时", 0));
        when(refunds.markQueryRetry(eq(REFUND_NO), anyString(), contains("TIMEOUT"), isNull(),
                eq(NOW.plusSeconds(2)), eq(1), eq(NOW))).thenReturn(1);

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        verify(refunds).markQueryRetry(eq(REFUND_NO), anyString(), contains("TIMEOUT"), isNull(),
                eq(NOW.plusSeconds(2)), eq(1), eq(NOW));
        verify(refunds, never()).markFailed(anyString(), anyString(), any(), any(), any(), any(),
                any(), anyInt(), any());
        verify(applier, never()).applyRefundSuccess(anyString(), any(), any(), any());
        verify(attempts).insert(eq(REFUND_NO), eq(1), anyString(), eq("QUERY"), eq("TIMEOUT"),
                contains("支付渠道调用超时"), anyLong(), isNull(), eq(NOW));
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "query",
                "result", "TIMEOUT").count());
        assertEquals(0L, registry.counter("refund_state_total", "status", "FAILED").count());
    }

    @Test
    void queryNotFoundKeepsStatusAndRecordsNotFoundBackoff() {
        Refund processing = refund(RefundStatus.PROCESSING, 0);
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(processing, processing);
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(channel.queryRefund(CHANNEL_REFUND_NO)).thenReturn(null);
        when(refunds.markQueryRetry(eq(REFUND_NO), anyString(),
                eq("CHANNEL_REFUND_NOT_FOUND"), isNull(), eq(NOW.plusSeconds(2)), eq(1), eq(NOW)))
                .thenReturn(1);

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        verify(refunds).markQueryRetry(eq(REFUND_NO), anyString(),
                eq("CHANNEL_REFUND_NOT_FOUND"), isNull(), eq(NOW.plusSeconds(2)), eq(1), eq(NOW));
        verify(attempts).insert(eq(REFUND_NO), eq(1), anyString(), eq("QUERY"), eq("UNKNOWN"),
                eq("CHANNEL_REFUND_NOT_FOUND"), anyLong(), eq("not_found"), eq(NOW));
        assertEquals(1.0, registry.counter("refund_channel_call_total", "operation", "query",
                "result", "UNKNOWN").count());
    }

    @Test
    void staleQueryFailureDoesNotRegressSucceededRefund() {
        Refund processing = refund(RefundStatus.PROCESSING, 0);
        Refund succeeded = refund(RefundStatus.SUCCEEDED, 1);
        when(refunds.findByRefundNo(REFUND_NO)).thenReturn(processing, succeeded);
        when(attempts.maxAttemptNo(REFUND_NO)).thenReturn(0);
        when(channel.queryRefund(CHANNEL_REFUND_NO)).thenReturn(new ChannelRefund(CHANNEL_REFUND_NO,
                REFUND_NO, "MPAY-1", 400L, "FAILED", "迟到失败", NOW, NOW, NOW));
        when(refunds.markFailed(eq(REFUND_NO), anyString(), eq(CHANNEL_REFUND_NO), eq("FAILED"),
                eq("迟到失败"), eq("迟到失败"), eq(NOW), eq(1), eq(NOW))).thenReturn(0);

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        assertEquals(1.0, registry.counter("refund_lease_lost_total").count());
        assertEquals(0L, registry.counter("refund_state_total", "status", "FAILED").count());
    }

    @Test
    void pollOnceRefreshesUnknownAgedGaugeAndLogsSample() {
        when(refunds.findQueryCandidateRefundNos(any(), anyInt())).thenReturn(List.of());
        when(refunds.countUnknownAged(any())).thenReturn(2L, 0L);
        when(refunds.listUnknownAged(any(), eq(20))).thenReturn(List.of("REF-aged-1", "REF-aged-2"));

        int first = worker.pollOnce();
        int second = worker.pollOnce();

        assertEquals(0, first);
        assertEquals(0, second);
        verify(refunds).listUnknownAged(any(), eq(20));
        assertEquals(0.0, registry.get(RefundMetrics.UNKNOWN_AGED_GAUGE).gauge().value());
    }

    @Test
    void pollOnceExposesAgedUnknownCountOnGauge() {
        when(refunds.findQueryCandidateRefundNos(any(), anyInt())).thenReturn(List.of());
        when(refunds.countUnknownAged(any())).thenReturn(3L);
        when(refunds.listUnknownAged(any(), eq(20))).thenReturn(List.of("REF-aged-1"));

        worker.pollOnce();

        assertEquals(3.0, registry.get(RefundMetrics.UNKNOWN_AGED_GAUGE).gauge().value());
        verify(refunds).listUnknownAged(any(), eq(20));
    }

    @Test
    void lostLeaseSkipsQuery() {
        when(refunds.claimForQuery(eq(REFUND_NO), anyString(), any(), any())).thenReturn(0);

        int processed = worker.pollOnce();

        assertEquals(0, processed);
        verifyNoInteractions(channel);
        verifyNoInteractions(applier);
        verify(refunds, never()).findByRefundNo(anyString());
    }

    private static Refund refund(RefundStatus status, int attemptCount) {
        return new Refund(REFUND_ID, REFUND_NO, USER, ORDER_ID, PAYMENT_ID, 400L, "reason", status,
                "k1", status == RefundStatus.SUCCEEDED ? NOW : null, null, NOW.minusMinutes(1),
                null, CHANNEL_REFUND_NO, status == RefundStatus.PROCESSING
                        || status == RefundStatus.UNKNOWN ? "PROCESSING" : "SUCCEEDED",
                attemptCount, null, null, null, null, NOW.minusMinutes(1), null);
    }
}
