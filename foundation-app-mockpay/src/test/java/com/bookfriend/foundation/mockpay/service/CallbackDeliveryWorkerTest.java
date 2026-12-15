package com.bookfriend.foundation.mockpay.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.mockpay.config.ChannelProperties;
import com.bookfriend.foundation.mockpay.domain.CallbackDelivery;
import com.bookfriend.foundation.mockpay.domain.CallbackDeliveryStatus;
import com.bookfriend.foundation.mockpay.domain.CallbackEventType;
import com.bookfriend.foundation.mockpay.service.CallbackDeliveryService.ClaimBatch;
import com.bookfriend.foundation.mockpay.service.CallbackDeliveryService.ClaimedDelivery;
import com.bookfriend.foundation.mockpay.service.CallbackSender.SendResult;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class CallbackDeliveryWorkerTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-12-16T05:30:00.123Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 16, 5, 30, 0, 123_000_000);
    private static final String OWNER = "test-owner";
    private static final String TARGET = "http://127.0.0.1:9/api/payments/mock/callback";

    private CallbackDeliveryService deliveries;
    private CallbackSender sender;
    private MockPayMetrics metrics;
    private MockPayTestControl testControl;
    private ChannelProperties properties;
    private CallbackDeliveryWorker worker;

    @BeforeEach
    void setUp() {
        deliveries = mock(CallbackDeliveryService.class);
        sender = mock(CallbackSender.class);
        metrics = mock(MockPayMetrics.class);
        properties = new ChannelProperties();
        properties.getCallback().setBatchSize(10);
        properties.getCallback().setLeaseSeconds(30);
        properties.getCallback().setMaxAttempts(3);
        properties.getCallback().setRetryBaseMs(100);
        properties.getCallback().setRetryMaxMs(250);
        testControl = new MockPayTestControl(properties);
        worker = new CallbackDeliveryWorker(deliveries, sender, testControl, metrics, properties,
                CLOCK, OWNER);
    }

    private static CallbackDelivery delivery(int attemptCount, int maxAttempts) {
        return new CallbackDelivery(7L, "MPEVT-1", CallbackEventType.PAYMENT_SUCCEEDED, "PAY-1",
                "MPTXN-1", TARGET, "{\"eventId\":\"MPEVT-1\"}", "sha", null,
                CallbackDeliveryStatus.NEW, attemptCount, maxAttempts, NOW, null, null, null,
                NOW, NOW, null);
    }

    private void claim(CallbackDelivery delivery, int attemptNumber) {
        when(deliveries.claimDue(any(), anyInt(), anyString(), anyLong()))
                .thenReturn(new ClaimBatch(List.of(new ClaimedDelivery(delivery, attemptNumber)),
                        List.of()));
    }

    @Test
    void deliveryDisabledSkipsClaimAndSend() {
        testControl.setDeliveryEnabled(false);
        worker.deliverDue();
        verifyNoInteractions(deliveries, sender, metrics);
    }

    @Test
    void deliveredMarksDeliveredAndCountsMetric() {
        CallbackDelivery row = delivery(0, 3);
        claim(row, 1);
        when(sender.send(row)).thenReturn(new SendResult(true, null, "sig-1"));
        when(deliveries.markDelivered(7L, OWNER, "sig-1", NOW)).thenReturn(1);

        worker.deliverDue();

        verify(deliveries).claimDue(NOW, 10, OWNER, 30L);
        verify(sender).send(row);
        verify(deliveries).markDelivered(7L, OWNER, "sig-1", NOW);
        verify(metrics).callbackDelivery("delivered");
        verify(metrics, never()).callbackDelivery("retry");
        verify(metrics, never()).callbackDelivery("dead");
    }

    @Test
    void forcedFailureSkipsHttpAndRetriesWithBaseDelay() {
        testControl.setFailCallbackAttempts(1);
        CallbackDelivery row = delivery(0, 3);
        claim(row, 1);
        when(deliveries.markRetry(7L, OWNER, NOW.plusNanos(100_000_000L), "FORCED_FAILURE",
                null, NOW)).thenReturn(1);

        worker.deliverDue();

        verifyNoInteractions(sender);
        verify(deliveries).markRetry(7L, OWNER, NOW.plusNanos(100_000_000L), "FORCED_FAILURE",
                null, NOW);
        verify(metrics).callbackDelivery("retry");
        assertThat(testControl.failCallbackAttempts()).isZero();
    }

    @Test
    void forcedFailureOnSecondAttemptUsesExponentialBackoff() {
        testControl.setFailCallbackAttempts(1);
        CallbackDelivery row = delivery(1, 3);
        claim(row, 2);
        when(deliveries.markRetry(7L, OWNER, NOW.plusNanos(200_000_000L), "FORCED_FAILURE",
                null, NOW)).thenReturn(1);

        worker.deliverDue();

        verifyNoInteractions(sender);
        verify(deliveries).markRetry(7L, OWNER, NOW.plusNanos(200_000_000L), "FORCED_FAILURE",
                null, NOW);
        verify(metrics).callbackDelivery("retry");
    }

    @Test
    void forcedFailureOnLastAttemptGoesDead() {
        testControl.setFailCallbackAttempts(1);
        CallbackDelivery row = delivery(2, 3);
        claim(row, 3);
        when(deliveries.markDead(7L, OWNER, "FORCED_FAILURE", null, NOW)).thenReturn(1);

        worker.deliverDue();

        verifyNoInteractions(sender);
        verify(deliveries).markDead(7L, OWNER, "FORCED_FAILURE", null, NOW);
        verify(metrics).callbackDelivery("dead");
        verify(deliveries, never()).markRetry(anyLong(), anyString(), any(), anyString(), any(),
                any());
    }

    @Test
    void receiverFailureRetriesWithBackoff() {
        CallbackDelivery row = delivery(1, 3);
        claim(row, 2);
        when(sender.send(row)).thenReturn(new SendResult(false, "HTTP_500:boom", "sig-2"));
        when(deliveries.markRetry(7L, OWNER, NOW.plusNanos(200_000_000L), "HTTP_500:boom",
                "sig-2", NOW)).thenReturn(1);

        worker.deliverDue();

        verify(sender).send(row);
        verify(deliveries).markRetry(7L, OWNER, NOW.plusNanos(200_000_000L), "HTTP_500:boom",
                "sig-2", NOW);
        verify(metrics).callbackDelivery("retry");
        verify(metrics, never()).callbackDelivery("dead");
    }

    @Test
    void receiverFailureOnLastAttemptGoesDead() {
        CallbackDelivery row = delivery(2, 3);
        claim(row, 3);
        when(sender.send(row)).thenReturn(new SendResult(false, "TIMEOUT", "sig-3"));
        when(deliveries.markDead(7L, OWNER, "TIMEOUT", "sig-3", NOW)).thenReturn(1);

        worker.deliverDue();

        verify(sender).send(row);
        verify(deliveries).markDead(7L, OWNER, "TIMEOUT", "sig-3", NOW);
        verify(metrics).callbackDelivery("dead");
        verify(metrics, never()).callbackDelivery("retry");
    }

    @Test
    void leaseLostDoesNotCountDelivery() {
        CallbackDelivery row = delivery(0, 3);
        claim(row, 1);
        when(sender.send(row)).thenReturn(new SendResult(true, null, "sig-1"));
        when(deliveries.markDelivered(7L, OWNER, "sig-1", NOW)).thenReturn(0);

        worker.deliverDue();

        verify(sender).send(row);
        verify(metrics, never()).callbackDelivery(anyString());
    }

    @Test
    void deadOnClaimCountsDeadWithoutSending() {
        CallbackDelivery exhausted = delivery(3, 3);
        when(deliveries.claimDue(any(), anyInt(), anyString(), anyLong()))
                .thenReturn(new ClaimBatch(List.of(), List.of(exhausted)));

        worker.deliverDue();

        verify(metrics).callbackDelivery("dead");
        verifyNoInteractions(sender);
    }

    @Test
    void oversizedErrorIsTruncatedToColumnLimit() {
        CallbackDelivery row = delivery(0, 3);
        claim(row, 1);
        String longError = "x".repeat(1200);
        when(sender.send(row)).thenReturn(new SendResult(false, longError, "sig-1"));
        when(deliveries.markRetry(eq(7L), eq(OWNER), any(), anyString(), eq("sig-1"), eq(NOW)))
                .thenReturn(1);

        worker.deliverDue();

        ArgumentCaptor<String> error = ArgumentCaptor.forClass(String.class);
        verify(deliveries).markRetry(eq(7L), eq(OWNER), any(), error.capture(), eq("sig-1"),
                eq(NOW));
        assertThat(error.getValue()).hasSize(1000);
    }

    @Test
    void blankErrorFallsBackToDeliveryFailed() {
        CallbackDelivery row = delivery(0, 3);
        claim(row, 1);
        when(sender.send(row)).thenReturn(new SendResult(false, "  ", "sig-1"));
        when(deliveries.markRetry(eq(7L), eq(OWNER), any(), eq("DELIVERY_FAILED"), eq("sig-1"),
                eq(NOW))).thenReturn(1);

        worker.deliverDue();

        verify(deliveries).markRetry(eq(7L), eq(OWNER), any(), eq("DELIVERY_FAILED"),
                eq("sig-1"), eq(NOW));
    }
}
