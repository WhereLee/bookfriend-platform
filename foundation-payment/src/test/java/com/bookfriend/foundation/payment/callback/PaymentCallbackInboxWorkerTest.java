package com.bookfriend.foundation.payment.callback;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.payment.domain.PaymentCallbackRecord;
import com.bookfriend.foundation.payment.persistence.PaymentCallbackMapper;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import com.bookfriend.foundation.payment.service.PaymentService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class PaymentCallbackInboxWorkerTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final long TIMESTAMP = Instant.now(CLOCK).getEpochSecond();
    private static final String SECRET = "unit-test-callback-secret";
    private static final String NONCE = "nonce-0123456789abcdef";
    private static final byte[] PAYLOAD =
            "{\"paymentNo\":\"PAY-1\",\"externalTxnId\":\"MPTXN-1\",\"amountCents\":1000,"
                    .concat("\"status\":\"SUCCESS\"}").getBytes(StandardCharsets.UTF_8);
    private static final String PAYLOAD_SHA = PaymentChannelProtocol.sha256Hex(PAYLOAD);
    private static final String SIGNATURE = HmacSigner.sign(SECRET, "POST",
            PaymentChannelProtocol.CALLBACK_PATH, String.valueOf(TIMESTAMP), NONCE, PAYLOAD);

    private PaymentCallbackMapper mapper;
    private PaymentService payments;
    private PaymentCallbackInboxHooks hooks;
    private PlatformTransactionManager txManager;
    private SimpleMeterRegistry registry;
    private PaymentCallbackInboxMetrics metrics;
    private PaymentCallbackInboxWorker worker;
    private final AtomicReference<String> leaseOwner = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        mapper = mock(PaymentCallbackMapper.class);
        payments = mock(PaymentService.class);
        hooks = mock(PaymentCallbackInboxHooks.class);
        txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        registry = new SimpleMeterRegistry();
        metrics = new PaymentCallbackInboxMetrics(registry, mapper, CLOCK);
        worker = newWorker(5, 1000L, 60000L);
        when(mapper.claim(anyLong(), anyString(), any(), any())).thenAnswer(invocation -> {
            leaseOwner.set(invocation.getArgument(1));
            return 1;
        });
        when(mapper.markProcessed(anyLong(), anyString(), any())).thenReturn(1);
        when(mapper.markRetry(anyLong(), anyString(), anyString(), any(), any())).thenReturn(1);
        when(mapper.markDead(anyLong(), anyString(), anyString(), any())).thenReturn(1);
        when(mapper.markLeaseExpiredDead(anyLong(), any())).thenReturn(1);
    }

    @Test
    void claimsAndProcessesRecordInOwnTransaction() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(candidate(1L, "RECEIVED", 0)));
        when(mapper.lockById(1L)).thenAnswer(invocation ->
                record(1L, "PAY-1", "MPTXN-1", "PROCESSING", 1, leaseOwner.get()));
        when(mapper.findOldestPendingReceivedAt()).thenReturn(NOW.minusSeconds(5));
        when(mapper.countPending()).thenReturn(1L);
        when(mapper.countDead()).thenReturn(0L);

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        String lease = leaseOwner.get();
        verify(mapper).claim(1L, lease, NOW.plusSeconds(30), NOW);
        verify(hooks).afterClaim(1L, lease);
        verify(hooks).beforeApply(1L);
        verify(hooks).afterApply(1L);
        ArgumentCaptor<PaymentCallbackRecord> recordCaptor =
                ArgumentCaptor.forClass(PaymentCallbackRecord.class);
        verify(payments).applyVerifiedCallback(recordCaptor.capture());
        PaymentCallbackRecord applied = recordCaptor.getValue();
        assertEquals("PAY-1", applied.paymentNo());
        assertEquals("MPTXN-1", applied.externalTxnId());
        assertEquals("PROCESSING", applied.status());
        assertEquals(lease, applied.leaseOwner());
        verify(mapper).markProcessed(1L, lease, NOW);
        verify(mapper, never()).markRetry(anyLong(), anyString(), anyString(), any(), any());
        verify(mapper, never()).markDead(anyLong(), anyString(), anyString(), any());
        assertEquals(1.0, counter("payment_callback_inbox_processed_total"));
        assertEquals(0.0, counter("payment_callback_inbox_retry_total"));
        assertEquals(0.0, counter("payment_callback_inbox_dead_total"));
        assertEquals(5.0, gauge("payment_callback_inbox_oldest_age_seconds"));
        assertEquals(1.0, gauge("bookfriend_payment_callback_inbox_pending"));
        assertEquals(0.0, gauge("bookfriend_payment_callback_inbox_dead"));
    }

    @Test
    void backoffFollowsExponentialScheduleAndCapsAtMax() {
        PaymentCallbackInboxWorker slowWorker = newWorker(10, 1000L, 60000L);
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(
                candidate(1L, "RECEIVED", 0),
                candidate(2L, "RETRY", 1),
                candidate(3L, "RECEIVED", 2),
                candidate(4L, "RETRY", 7)));
        when(mapper.lockById(anyLong())).thenAnswer(invocation ->
                record(invocation.getArgument(0), "PAY-1", "MPTXN-1", "PROCESSING", 1,
                        leaseOwner.get()));
        when(payments.applyVerifiedCallback(any()))
                .thenThrow(new IllegalStateException("boom"));

        int processed = slowWorker.pollOnce();

        assertEquals(0, processed);
        ArgumentCaptor<LocalDateTime> nextAttemptCaptor =
                ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<String> errorCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper, times(4)).markRetry(anyLong(), anyString(), errorCaptor.capture(),
                nextAttemptCaptor.capture(), any());
        assertEquals(List.of(NOW.plusSeconds(1), NOW.plusSeconds(2), NOW.plusSeconds(4),
                NOW.plusSeconds(60)), nextAttemptCaptor.getAllValues());
        assertEquals("IllegalStateException: boom", errorCaptor.getValue());
        assertEquals(4.0, counter("payment_callback_inbox_retry_total"));
        assertEquals(0.0, counter("payment_callback_inbox_processed_total"));
        assertEquals(0.0, counter("payment_callback_inbox_dead_total"));
    }

    @Test
    void truncatesLastErrorToOneThousandCharacters() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(candidate(1L, "RECEIVED", 0)));
        when(mapper.lockById(1L)).thenAnswer(invocation ->
                record(1L, "PAY-1", "MPTXN-1", "PROCESSING", 1, leaseOwner.get()));
        when(payments.applyVerifiedCallback(any()))
                .thenThrow(new IllegalStateException("x".repeat(1500)));

        assertEquals(0, worker.pollOnce());

        ArgumentCaptor<String> errorCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper).markRetry(eq(1L), anyString(), errorCaptor.capture(),
                eq(NOW.plusSeconds(1)), eq(NOW));
        assertEquals(1000, errorCaptor.getValue().length());
        assertEquals("IllegalStateException: " + "x".repeat(1000 - "IllegalStateException: ".length()),
                errorCaptor.getValue());
    }

    @Test
    void marksDeadWhenAttemptsReachMaximum() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(candidate(1L, "RETRY", 4)));
        when(mapper.lockById(1L)).thenAnswer(invocation ->
                record(1L, "PAY-1", "MPTXN-1", "PROCESSING", 5, leaseOwner.get()));
        when(payments.applyVerifiedCallback(any()))
                .thenThrow(new PaymentExceptions.PaymentConflictException("回调金额不一致"));

        assertEquals(0, worker.pollOnce());

        verify(mapper).markDead(1L, leaseOwner.get(), "PaymentConflictException: 回调金额不一致",
                NOW);
        verify(mapper, never()).markRetry(anyLong(), anyString(), anyString(), any(), any());
        assertEquals(1.0, counter("payment_callback_inbox_dead_total"));
        assertEquals(0.0, counter("payment_callback_inbox_retry_total"));
        assertEquals(0.0, counter("payment_callback_inbox_processed_total"));
    }

    @Test
    void leaseExpiredBeyondMaxAttemptsIsMarkedDeadWithoutProcessing() {
        PaymentCallbackInboxWorker limited = newWorker(5, 1000L, 60000L);
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(
                candidate(7L, "PROCESSING", 5),
                candidate(8L, "RECEIVED", 0)));
        when(mapper.claim(eq(7L), anyString(), any(), any())).thenReturn(0);
        when(mapper.claim(eq(8L), anyString(), any(), any())).thenAnswer(invocation -> {
            leaseOwner.set(invocation.getArgument(1));
            return 1;
        });
        when(mapper.lockById(8L)).thenAnswer(invocation ->
                record(8L, "PAY-2", "MPTXN-2", "PROCESSING", 1, leaseOwner.get()));

        int processed = limited.pollOnce();

        assertEquals(1, processed);
        verify(mapper).markLeaseExpiredDead(7L, NOW);
        verify(mapper, never()).claim(eq(7L), anyString(), any(), any());
        verify(mapper, never()).lockById(7L);
        verify(mapper).markProcessed(8L, leaseOwner.get(), NOW);
        assertEquals(1.0, counter("payment_callback_inbox_dead_total"));
        assertEquals(1.0, counter("payment_callback_inbox_processed_total"));
    }

    @Test
    void leaseExpiredBelowMaxAttemptsIsReclaimed() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(
                candidate(7L, "PROCESSING", 2)));
        when(mapper.lockById(7L)).thenAnswer(invocation ->
                record(7L, "PAY-7", "MPTXN-7", "PROCESSING", 3, leaseOwner.get()));

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        verify(mapper, never()).markLeaseExpiredDead(anyLong(), any());
        verify(mapper).claim(7L, leaseOwner.get(), NOW.plusSeconds(30), NOW);
        verify(mapper).markProcessed(7L, leaseOwner.get(), NOW);
        assertEquals(1.0, counter("payment_callback_inbox_processed_total"));
    }

    @Test
    void abandonsRecordWhenLeaseLostBeforeMarkingProcessed() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(candidate(1L, "RECEIVED", 0)));
        when(mapper.lockById(1L)).thenAnswer(invocation ->
                record(1L, "PAY-1", "MPTXN-1", "PROCESSING", 1, leaseOwner.get()));
        when(mapper.markProcessed(anyLong(), anyString(), any())).thenReturn(0);

        assertEquals(0, worker.pollOnce());

        verify(mapper).markProcessed(1L, leaseOwner.get(), NOW);
        verify(mapper, never()).markRetry(anyLong(), anyString(), anyString(), any(), any());
        verify(mapper, never()).markDead(anyLong(), anyString(), anyString(), any());
        verify(txManager, atLeastOnce()).rollback(any());
        assertEquals(0.0, counter("payment_callback_inbox_processed_total"));
        assertEquals(0.0, counter("payment_callback_inbox_retry_total"));
        assertEquals(0.0, counter("payment_callback_inbox_dead_total"));
    }

    @Test
    void skipsRecordWhoseLeaseOwnerDoesNotMatch() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(candidate(1L, "RECEIVED", 0)));
        when(mapper.lockById(1L)).thenReturn(
                record(1L, "PAY-1", "MPTXN-1", "PROCESSING", 1, "other-lease-owner"));

        assertEquals(0, worker.pollOnce());

        verify(payments, never()).applyVerifiedCallback(any());
        verify(mapper, never()).markProcessed(anyLong(), anyString(), any());
        verify(mapper, never()).markRetry(anyLong(), anyString(), anyString(), any(), any());
        verify(mapper, never()).markDead(anyLong(), anyString(), anyString(), any());
        verify(txManager, never()).rollback(any());
    }

    @Test
    void afterClaimHookFailureLeavesRecordForRecoveryAndDoesNotBlockOthers() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(
                candidate(1L, "RECEIVED", 0),
                candidate(2L, "RECEIVED", 0)));
        when(mapper.lockById(2L)).thenAnswer(invocation ->
                record(2L, "PAY-2", "MPTXN-2", "PROCESSING", 1, leaseOwner.get()));
        doThrow(new IllegalStateException("crash after claim"))
                .when(hooks).afterClaim(eq(1L), anyString());

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        verify(mapper, never()).lockById(1L);
        verify(payments, never()).applyVerifiedCallback(argThat(record -> record.id() == 1L));
        verify(payments).applyVerifiedCallback(argThat(record -> record.id() == 2L));
        verify(mapper).markProcessed(2L, leaseOwner.get(), NOW);
        verify(mapper, never()).markRetry(anyLong(), anyString(), anyString(), any(), any());
        verify(mapper, never()).markDead(anyLong(), anyString(), anyString(), any());
        verify(hooks, never()).beforeApply(1L);
        assertEquals(1.0, counter("payment_callback_inbox_processed_total"));
    }

    @Test
    void beforeApplyHookFailureRollsBackAndRetriesWithoutApplying() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(candidate(1L, "RECEIVED", 0)));
        when(mapper.lockById(1L)).thenAnswer(invocation ->
                record(1L, "PAY-1", "MPTXN-1", "PROCESSING", 1, leaseOwner.get()));
        doThrow(new IllegalStateException("before apply boom"))
                .when(hooks).beforeApply(1L);

        assertEquals(0, worker.pollOnce());

        verify(payments, never()).applyVerifiedCallback(any());
        verify(hooks, never()).afterApply(1L);
        verify(mapper, never()).markProcessed(anyLong(), anyString(), any());
        verify(mapper).markRetry(1L, leaseOwner.get(),
                "IllegalStateException: before apply boom", NOW.plusSeconds(1), NOW);
        verify(txManager, atLeastOnce()).rollback(any());
        assertEquals(1.0, counter("payment_callback_inbox_retry_total"));
    }

    @Test
    void afterApplyHookFailureRollsBackAndRetries() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(candidate(1L, "RECEIVED", 0)));
        when(mapper.lockById(1L)).thenAnswer(invocation ->
                record(1L, "PAY-1", "MPTXN-1", "PROCESSING", 1, leaseOwner.get()));
        doThrow(new IllegalStateException("after apply boom"))
                .when(hooks).afterApply(1L);

        assertEquals(0, worker.pollOnce());

        verify(payments).applyVerifiedCallback(any());
        verify(mapper, never()).markProcessed(anyLong(), anyString(), any());
        verify(mapper).markRetry(1L, leaseOwner.get(),
                "IllegalStateException: after apply boom", NOW.plusSeconds(1), NOW);
        verify(txManager, atLeastOnce()).rollback(any());
        assertEquals(1.0, counter("payment_callback_inbox_retry_total"));
        assertEquals(0.0, counter("payment_callback_inbox_processed_total"));
    }

    @Test
    void rejectsUnverifiedTamperedAndBadlySignedRecords() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(
                candidate(1L, "RECEIVED", 0),
                candidate(2L, "RECEIVED", 0),
                candidate(3L, "RECEIVED", 0),
                candidate(4L, "RECEIVED", 0)));
        when(mapper.lockById(anyLong())).thenAnswer(invocation -> {
            long id = invocation.getArgument(0);
            String lease = leaseOwner.get();
            if (id == 1L) {
                return new PaymentCallbackRecord(1L, "PAY-1", "MPTXN-1", PAYLOAD_SHA, SIGNATURE,
                        NOW, false, 1000L, "SUCCESS", null, PAYLOAD, false, TIMESTAMP, NONCE,
                        "PROCESSING", 1, NOW, NOW.plusSeconds(30), lease, null, null, NOW);
            }
            if (id == 2L) {
                return new PaymentCallbackRecord(2L, "PAY-2", "MPTXN-2", PAYLOAD_SHA, SIGNATURE,
                        NOW, false, 1000L, "SUCCESS", null,
                        "{\"tampered\":true}".getBytes(StandardCharsets.UTF_8), true, TIMESTAMP,
                        NONCE, "PROCESSING", 1, NOW, NOW.plusSeconds(30), lease, null, null, NOW);
            }
            if (id == 3L) {
                return new PaymentCallbackRecord(3L, "PAY-3", "MPTXN-3", PAYLOAD_SHA, "deadbeef",
                        NOW, false, 1000L, "SUCCESS", null, PAYLOAD, true, TIMESTAMP, NONCE,
                        "PROCESSING", 1, NOW, NOW.plusSeconds(30), lease, null, null, NOW);
            }
            return new PaymentCallbackRecord(4L, "PAY-4", "MPTXN-4", PAYLOAD_SHA, SIGNATURE,
                    NOW, false, 1000L, "SUCCESS", null, PAYLOAD, true, null, NONCE,
                    "PROCESSING", 1, NOW, NOW.plusSeconds(30), lease, null, null, NOW);
        });

        assertEquals(0, worker.pollOnce());

        ArgumentCaptor<String> errorCaptor = ArgumentCaptor.forClass(String.class);
        verify(mapper, times(4)).markRetry(anyLong(), anyString(), errorCaptor.capture(), any(),
                any());
        List<String> errors = errorCaptor.getAllValues();
        assertEquals("PayloadIntegrityException: 未验签的回调记录不允许处理", errors.get(0));
        assertEquals("PayloadIntegrityException: 回调负载摘要不一致", errors.get(1));
        assertEquals("PayloadIntegrityException: 回调签名重验失败", errors.get(2));
        assertEquals("PayloadIntegrityException: 回调签名信息缺失", errors.get(3));
        verify(payments, never()).applyVerifiedCallback(any());
        verify(hooks, never()).beforeApply(anyLong());
        assertEquals(4.0, counter("payment_callback_inbox_retry_total"));
    }

    @Test
    void poisonRecordDoesNotBlockFollowingRecordsInSameBatch() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(
                candidate(1L, "RECEIVED", 0),
                candidate(2L, "RECEIVED", 0)));
        when(mapper.lockById(1L)).thenAnswer(invocation ->
                record(1L, "PAY-1", "MPTXN-1", "PROCESSING", 1, leaseOwner.get()));
        when(mapper.lockById(2L)).thenAnswer(invocation ->
                record(2L, "PAY-2", "MPTXN-2", "PROCESSING", 1, leaseOwner.get()));
        when(payments.applyVerifiedCallback(argThat(record -> "PAY-1".equals(record.paymentNo()))))
                .thenThrow(new PaymentExceptions.PaymentConflictException("回调金额不一致"));

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        verify(mapper).markRetry(1L, leaseOwner.get(),
                "PaymentConflictException: 回调金额不一致", NOW.plusSeconds(1), NOW);
        verify(mapper).markProcessed(2L, leaseOwner.get(), NOW);
        verify(mapper, never()).markDead(anyLong(), anyString(), anyString(), any());
        assertEquals(1.0, counter("payment_callback_inbox_retry_total"));
        assertEquals(1.0, counter("payment_callback_inbox_processed_total"));
    }

    @Test
    void failureRecordingErrorDoesNotAbortBatch() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(
                candidate(1L, "RECEIVED", 0),
                candidate(2L, "RECEIVED", 0)));
        when(mapper.lockById(1L)).thenAnswer(invocation ->
                record(1L, "PAY-1", "MPTXN-1", "PROCESSING", 1, leaseOwner.get()));
        when(mapper.lockById(2L)).thenAnswer(invocation ->
                record(2L, "PAY-2", "MPTXN-2", "PROCESSING", 1, leaseOwner.get()));
        when(payments.applyVerifiedCallback(argThat(record -> "PAY-1".equals(record.paymentNo()))))
                .thenThrow(new IllegalStateException("boom"));
        when(mapper.markRetry(anyLong(), anyString(), anyString(), any(), any()))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        verify(mapper).markProcessed(2L, leaseOwner.get(), NOW);
        assertEquals(0.0, counter("payment_callback_inbox_retry_total"));
        assertEquals(1.0, counter("payment_callback_inbox_processed_total"));
    }

    @Test
    void claimLostRaceSkipsCandidate() {
        when(mapper.lockClaimCandidates(NOW, 50)).thenReturn(List.of(
                candidate(1L, "RECEIVED", 0),
                candidate(2L, "RECEIVED", 0)));
        when(mapper.claim(eq(1L), anyString(), any(), any())).thenReturn(0);
        when(mapper.claim(eq(2L), anyString(), any(), any())).thenAnswer(invocation -> {
            leaseOwner.set(invocation.getArgument(1));
            return 1;
        });
        when(mapper.lockById(2L)).thenAnswer(invocation ->
                record(2L, "PAY-2", "MPTXN-2", "PROCESSING", 1, leaseOwner.get()));

        int processed = worker.pollOnce();

        assertEquals(1, processed);
        verify(mapper, never()).lockById(1L);
        verify(mapper).markProcessed(2L, leaseOwner.get(), NOW);
    }

    private PaymentCallbackInboxWorker newWorker(int maxAttempts, long retryBaseMs,
                                                 long retryMaxMs) {
        return new PaymentCallbackInboxWorker(mapper, payments, hooks, metrics, txManager, CLOCK,
                50, 30L, maxAttempts, retryBaseMs, retryMaxMs, SECRET);
    }

    private static PaymentCallbackRecord candidate(long id, String status, int attemptCount) {
        return new PaymentCallbackRecord(id, "PAY-" + id, "MPTXN-" + id, PAYLOAD_SHA, SIGNATURE,
                NOW.minusSeconds(1), false, 1000L, "SUCCESS", null, PAYLOAD, true, TIMESTAMP,
                NONCE, status, attemptCount, NOW.minusSeconds(1), null, null, null, null,
                NOW.minusSeconds(1));
    }

    private static PaymentCallbackRecord record(long id, String paymentNo, String externalTxnId,
                                                String status, int attemptCount, String leaseOwner) {
        return new PaymentCallbackRecord(id, paymentNo, externalTxnId, PAYLOAD_SHA, SIGNATURE,
                NOW.minusSeconds(1), false, 1000L, "SUCCESS", null, PAYLOAD, true, TIMESTAMP,
                NONCE, status, attemptCount, NOW.minusSeconds(1), NOW.plusSeconds(30), leaseOwner,
                null, null, NOW.minusSeconds(1));
    }

    private double counter(String name) {
        return registry.get(name).counter().count();
    }

    private double gauge(String name) {
        return registry.get(name).gauge().value();
    }
}
