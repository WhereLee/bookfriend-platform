package com.bookfriend.foundation.payment.callback;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.payment.domain.PaymentCallbackRecord;
import com.bookfriend.foundation.payment.persistence.PaymentCallbackMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class PaymentCallbackInboxServiceTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final byte[] PAYLOAD =
            "{\"paymentNo\":\"PAY-1\"}".getBytes(StandardCharsets.UTF_8);
    private static final String PAYLOAD_SHA = PaymentChannelProtocol.sha256Hex(PAYLOAD);
    private static final String SIGNATURE = "signature-value";
    private static final long TIMESTAMP = 1767225600L;
    private static final String NONCE = "nonce-0123456789abcdef";

    private PaymentCallbackMapper mapper;
    private PaymentCallbackInboxMetrics metrics;
    private PlatformTransactionManager txManager;
    private PaymentCallbackInboxService service;
    private PaymentCallbackInboxEntry entry;

    @BeforeEach
    void setUp() {
        mapper = mock(PaymentCallbackMapper.class);
        metrics = mock(PaymentCallbackInboxMetrics.class);
        txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        service = new PaymentCallbackInboxService(mapper, metrics, txManager, CLOCK);
        entry = new PaymentCallbackInboxEntry("PAY-1", "MPTXN-1", 1000L, "SUCCESS", "ok",
                PAYLOAD, SIGNATURE, TIMESTAMP, NONCE, PAYLOAD_SHA);
    }

    @Test
    void insertsNewCallbackAndMarksReceivedAfterCommit() {
        PaymentCallbackRecord stored = record(11L, "PAY-1", "MPTXN-1", PAYLOAD_SHA, "RECEIVED",
                false);
        when(mapper.findByPaymentAndExternal("PAY-1", "MPTXN-1")).thenReturn(null, stored);
        when(mapper.insertInbox("PAY-1", "MPTXN-1", PAYLOAD_SHA, SIGNATURE, PAYLOAD, TIMESTAMP,
                NONCE, NOW, 1000L, "SUCCESS", "ok", NOW, NOW)).thenReturn(1);

        PaymentCallbackInboxService.InboxAcceptResult result = service.accept(entry);

        assertEquals(11L, result.callbackId());
        assertFalse(result.duplicate());
        assertEquals("RECEIVED", result.status());
        verify(mapper).insertInbox("PAY-1", "MPTXN-1", PAYLOAD_SHA, SIGNATURE, PAYLOAD,
                TIMESTAMP, NONCE, NOW, 1000L, "SUCCESS", "ok", NOW, NOW);
        verify(metrics).received();
        verify(mapper, never()).lockByPaymentAndExternal(any(), any());
        verify(mapper, never()).lockByExternalTxnId(any());
        verify(txManager, never()).rollback(any());
    }

    @Test
    void treatsSameKeyAndSameHashAsDuplicateWithoutReinsertingOrLocking() {
        PaymentCallbackRecord existing = record(11L, "PAY-1", "MPTXN-1", PAYLOAD_SHA, "DEAD",
                false);
        when(mapper.findByPaymentAndExternal("PAY-1", "MPTXN-1")).thenReturn(existing);

        PaymentCallbackInboxService.InboxAcceptResult result = service.accept(entry);

        assertEquals(11L, result.callbackId());
        assertTrue(result.duplicate());
        assertEquals("DEAD", result.status());
        verify(mapper, never()).insertInbox(any(), any(), any(), any(), any(byte[].class), anyLong(),
                any(), any(), anyLong(), any(), any(), any(), any());
        verify(mapper, never()).lockByPaymentAndExternal(any(), any());
        verify(mapper, never()).lockByExternalTxnId(any());
        verifyNoInteractions(metrics);
        verify(txManager, never()).rollback(any());
    }

    @Test
    void rejectsSameKeyWithDifferentPayloadHash() {
        PaymentCallbackRecord existing = record(11L, "PAY-1", "MPTXN-1", "f".repeat(64),
                "RECEIVED", false);
        when(mapper.findByPaymentAndExternal("PAY-1", "MPTXN-1")).thenReturn(existing);

        PaymentCallbackExceptions.CallbackConflictException conflict = assertThrows(
                PaymentCallbackExceptions.CallbackConflictException.class,
                () -> service.accept(entry));
        assertEquals("同一回调键的负载摘要不一致", conflict.getMessage());
        verify(mapper, never()).insertInbox(any(), any(), any(), any(), any(byte[].class), anyLong(),
                any(), any(), anyLong(), any(), any(), any(), any());
        verify(mapper, never()).lockByPaymentAndExternal(any(), any());
        verifyNoInteractions(metrics);
        verify(txManager, atLeastOnce()).rollback(any());
    }

    @Test
    void rejectsExternalTxnOwnedByAnotherPayment() {
        when(mapper.findByPaymentAndExternal("PAY-1", "MPTXN-1")).thenReturn(null);
        when(mapper.findByExternalTxnId("MPTXN-1")).thenReturn(
                record(12L, "PAY-OTHER", "MPTXN-1", PAYLOAD_SHA, "RECEIVED", false));

        PaymentCallbackExceptions.CallbackConflictException conflict = assertThrows(
                PaymentCallbackExceptions.CallbackConflictException.class,
                () -> service.accept(entry));
        assertEquals("渠道流水号已关联其他支付单", conflict.getMessage());
        verify(mapper, never()).insertInbox(any(), any(), any(), any(), any(byte[].class), anyLong(),
                any(), any(), anyLong(), any(), any(), any(), any());
        verify(mapper, never()).lockByPaymentAndExternal(any(), any());
        verifyNoInteractions(metrics);
        verify(txManager, atLeastOnce()).rollback(any());
    }

    @Test
    void classifiesConcurrentDuplicateInsertAsDuplicateFromFreshRead() {
        when(mapper.findByPaymentAndExternal("PAY-1", "MPTXN-1")).thenReturn(null,
                record(11L, "PAY-1", "MPTXN-1", PAYLOAD_SHA, "RECEIVED", false));
        when(mapper.findByExternalTxnId("MPTXN-1")).thenReturn(null);
        when(mapper.insertInbox(any(), any(), any(), any(), any(byte[].class), anyLong(), any(),
                any(), anyLong(), any(), any(), any(), any()))
                .thenThrow(new DuplicateKeyException("dup"));

        PaymentCallbackInboxService.InboxAcceptResult result = service.accept(entry);

        assertTrue(result.duplicate());
        assertEquals(11L, result.callbackId());
        assertEquals("RECEIVED", result.status());
        verify(mapper, never()).lockByPaymentAndExternal(any(), any());
        verify(mapper, never()).lockByExternalTxnId(any());
        verifyNoInteractions(metrics);
        verify(txManager, atLeastOnce()).rollback(any());
    }

    @Test
    void classifiesConcurrentCrossPaymentInsertAsConflict() {
        when(mapper.findByPaymentAndExternal("PAY-1", "MPTXN-1")).thenReturn(null, null);
        when(mapper.findByExternalTxnId("MPTXN-1")).thenReturn(null,
                record(12L, "PAY-OTHER", "MPTXN-1", PAYLOAD_SHA, "RECEIVED", false));
        when(mapper.insertInbox(any(), any(), any(), any(), any(byte[].class), anyLong(), any(),
                any(), anyLong(), any(), any(), any(), any()))
                .thenThrow(new DuplicateKeyException("dup"));

        PaymentCallbackExceptions.CallbackConflictException conflict = assertThrows(
                PaymentCallbackExceptions.CallbackConflictException.class,
                () -> service.accept(entry));
        assertEquals("渠道流水号已关联其他支付单", conflict.getMessage());
        verify(mapper, never()).lockByPaymentAndExternal(any(), any());
        verify(mapper, never()).lockByExternalTxnId(any());
        verifyNoInteractions(metrics);
        verify(txManager, atLeastOnce()).rollback(any());
    }

    @Test
    void retriesClassificationOnceBeforeReportingConcurrentConflict() {
        when(mapper.findByPaymentAndExternal("PAY-1", "MPTXN-1")).thenReturn(null);
        when(mapper.findByExternalTxnId("MPTXN-1")).thenReturn(null);
        when(mapper.insertInbox(any(), any(), any(), any(), any(byte[].class), anyLong(), any(),
                any(), anyLong(), any(), any(), any(), any()))
                .thenThrow(new DuplicateKeyException("dup"));

        PaymentCallbackExceptions.CallbackConflictException conflict = assertThrows(
                PaymentCallbackExceptions.CallbackConflictException.class,
                () -> service.accept(entry));
        assertEquals("回调记录并发冲突，请重试", conflict.getMessage());
        verify(mapper, times(3)).findByPaymentAndExternal("PAY-1", "MPTXN-1");
        verify(mapper, times(3)).findByExternalTxnId("MPTXN-1");
        verify(mapper, never()).lockByPaymentAndExternal(any(), any());
        verify(mapper, never()).lockByExternalTxnId(any());
        verifyNoInteractions(metrics);
        verify(txManager, atLeastOnce()).rollback(any());
    }

    @Test
    void rejectsMissingRowAfterInsert() {
        when(mapper.findByPaymentAndExternal("PAY-1", "MPTXN-1")).thenReturn(null, null);
        when(mapper.findByExternalTxnId("MPTXN-1")).thenReturn(null);
        when(mapper.insertInbox(any(), any(), any(), any(), any(byte[].class), anyLong(), any(),
                any(), anyLong(), any(), any(), any(), any())).thenReturn(1);

        assertThrows(PaymentCallbackExceptions.CallbackConflictException.class,
                () -> service.accept(entry));
        verifyNoInteractions(metrics);
        verify(txManager, atLeastOnce()).rollback(any());
    }

    @Test
    void retriesDeadlockedInsertThenSucceeds() {
        DeadlockLoserDataAccessException deadlock =
                new DeadlockLoserDataAccessException("deadlock victim",
                        new IllegalStateException("victim"));
        PaymentCallbackRecord stored = record(11L, "PAY-1", "MPTXN-1", PAYLOAD_SHA, "RECEIVED",
                false);
        when(mapper.findByPaymentAndExternal("PAY-1", "MPTXN-1")).thenReturn(null, null, stored);
        when(mapper.findByExternalTxnId("MPTXN-1")).thenReturn(null, null);
        when(mapper.insertInbox(any(), any(), any(), any(), any(byte[].class), anyLong(), any(),
                any(), anyLong(), any(), any(), any(), any()))
                .thenThrow(deadlock).thenReturn(1);

        PaymentCallbackInboxService.InboxAcceptResult result = service.accept(entry);

        assertFalse(result.duplicate());
        assertEquals(11L, result.callbackId());
        verify(mapper, times(2)).insertInbox(any(), any(), any(), any(), any(byte[].class),
                anyLong(), any(), any(), anyLong(), any(), any(), any(), any());
        verify(metrics, times(1)).received();
        verify(txManager, atLeastOnce()).rollback(any());
    }

    @Test
    void classifiesDuplicateAfterDeadlockedInsertRetry() {
        DeadlockLoserDataAccessException deadlock =
                new DeadlockLoserDataAccessException("deadlock victim",
                        new IllegalStateException("victim"));
        PaymentCallbackRecord existing = record(11L, "PAY-1", "MPTXN-1", PAYLOAD_SHA, "RECEIVED",
                false);
        when(mapper.findByPaymentAndExternal("PAY-1", "MPTXN-1")).thenReturn(null, null, existing);
        when(mapper.findByExternalTxnId("MPTXN-1")).thenReturn(null, null);
        when(mapper.insertInbox(any(), any(), any(), any(), any(byte[].class), anyLong(), any(),
                any(), anyLong(), any(), any(), any(), any()))
                .thenThrow(deadlock).thenThrow(new DuplicateKeyException("dup"));

        PaymentCallbackInboxService.InboxAcceptResult result = service.accept(entry);

        assertTrue(result.duplicate());
        assertEquals(11L, result.callbackId());
        verify(mapper, times(2)).insertInbox(any(), any(), any(), any(), any(byte[].class),
                anyLong(), any(), any(), anyLong(), any(), any(), any(), any());
        verify(mapper, never()).lockByPaymentAndExternal(any(), any());
        verifyNoInteractions(metrics);
        verify(txManager, atLeastOnce()).rollback(any());
    }

    @Test
    void rethrowsContentionAfterExhaustingInsertAttempts() {
        DeadlockLoserDataAccessException deadlock =
                new DeadlockLoserDataAccessException("deadlock victim",
                        new IllegalStateException("victim"));
        when(mapper.findByPaymentAndExternal("PAY-1", "MPTXN-1")).thenReturn(null);
        when(mapper.findByExternalTxnId("MPTXN-1")).thenReturn(null);
        when(mapper.insertInbox(any(), any(), any(), any(), any(byte[].class), anyLong(), any(),
                any(), anyLong(), any(), any(), any(), any())).thenThrow(deadlock);

        DeadlockLoserDataAccessException thrown = assertThrows(
                DeadlockLoserDataAccessException.class, () -> service.accept(entry));

        assertSame(deadlock, thrown);
        verify(mapper, times(3)).insertInbox(any(), any(), any(), any(), any(byte[].class),
                anyLong(), any(), any(), anyLong(), any(), any(), any(), any());
        verify(mapper, never()).lockByPaymentAndExternal(any(), any());
        verifyNoInteractions(metrics);
        verify(txManager, times(3)).rollback(any());
    }

    private static PaymentCallbackRecord record(long id, String paymentNo, String externalTxnId,
                                                String payloadSha256, String status,
                                                boolean applied) {
        return new PaymentCallbackRecord(id, paymentNo, externalTxnId, payloadSha256, SIGNATURE,
                NOW, applied, 1000L, "SUCCESS", null, PAYLOAD, true, TIMESTAMP, NONCE, status, 0,
                NOW, null, null, null, null, NOW);
    }
}
