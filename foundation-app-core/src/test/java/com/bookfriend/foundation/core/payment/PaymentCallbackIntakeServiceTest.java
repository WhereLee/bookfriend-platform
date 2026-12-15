package com.bookfriend.foundation.core.payment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.common.HmacSigner;
import com.bookfriend.foundation.common.payment.PaymentChannelProtocol;
import com.bookfriend.foundation.payment.callback.PaymentCallbackExceptions;
import com.bookfriend.foundation.payment.callback.PaymentCallbackInboxEntry;
import com.bookfriend.foundation.payment.callback.PaymentCallbackInboxService;
import com.bookfriend.foundation.payment.callback.PaymentCallbackNonceService;
import com.bookfriend.foundation.payment.service.PaymentExceptions;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.CannotCreateTransactionException;
import tools.jackson.databind.json.JsonMapper;

class PaymentCallbackIntakeServiceTest {

    private static final String SECRET = "unit-test-callback-secret-0123456789";
    private static final String TARGET = PaymentChannelProtocol.CALLBACK_PATH;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"),
            ZoneOffset.UTC);
    private static final long NOW = Instant.now(CLOCK).getEpochSecond();

    private PaymentCallbackNonceService nonces;
    private PaymentCallbackInboxService inbox;
    private PaymentCallbackIntakeService service;

    @BeforeEach
    void setUp() {
        nonces = mock(PaymentCallbackNonceService.class);
        inbox = mock(PaymentCallbackInboxService.class);
        MockPaymentCallbackVerifier verifier = new MockPaymentCallbackVerifier(SECRET, 300,
                new MockEnvironment(), CLOCK);
        service = new PaymentCallbackIntakeService(verifier, nonces, inbox,
                JsonMapper.builder().build());
    }

    @Test
    void acceptsSignedCallbackAndStoresNormalizedInboxEntry() {
        String body = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", "  ok  ");
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        when(inbox.accept(any())).thenReturn(
                new PaymentCallbackInboxService.InboxAcceptResult(77L, false, "RECEIVED"));

        PaymentCallbackIntakeService.CallbackAcceptResponse response =
                service.accept(timestamp, nonce, signature, payload);

        assertEquals(true, response.accepted());
        assertEquals(false, response.duplicate());
        assertEquals("RECEIVED", response.status());
        assertEquals(77L, response.callbackId());
        verify(nonces).consume(nonce, NOW);
        ArgumentCaptor<PaymentCallbackInboxEntry> captor =
                ArgumentCaptor.forClass(PaymentCallbackInboxEntry.class);
        verify(inbox).accept(captor.capture());
        PaymentCallbackInboxEntry entry = captor.getValue();
        assertEquals("PAY-1", entry.paymentNo());
        assertEquals("MPTXN-1", entry.externalTxnId());
        assertEquals(1000L, entry.amountCents());
        assertEquals("SUCCESS", entry.callbackStatus());
        assertEquals("ok", entry.reason());
        assertEquals(signature, entry.signature());
        assertEquals(NOW, entry.signatureTimestamp());
        assertEquals(nonce, entry.signatureNonce());
        assertEquals(PaymentChannelProtocol.sha256Hex(payload), entry.payloadSha256());
        assertEquals(body, new String(entry.rawPayload(), StandardCharsets.UTF_8));
    }

    @Test
    void normalizesLowercaseStatusAndUppercasesIt() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "success", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        when(inbox.accept(any())).thenReturn(
                new PaymentCallbackInboxService.InboxAcceptResult(1L, false, "RECEIVED"));

        service.accept(timestamp, nonce, signature, payload);

        ArgumentCaptor<PaymentCallbackInboxEntry> captor =
                ArgumentCaptor.forClass(PaymentCallbackInboxEntry.class);
        verify(inbox).accept(captor.capture());
        assertEquals("SUCCESS", captor.getValue().callbackStatus());
        assertNull(captor.getValue().reason());
    }

    @Test
    void returnsExistingStatusForDuplicateCallback() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        when(inbox.accept(any())).thenReturn(
                new PaymentCallbackInboxService.InboxAcceptResult(9L, true, "DEAD"));

        PaymentCallbackIntakeService.CallbackAcceptResponse response =
                service.accept(timestamp, nonce, signature, payload);

        assertEquals(true, response.accepted());
        assertEquals(true, response.duplicate());
        assertEquals("DEAD", response.status());
        assertEquals(9L, response.callbackId());
    }

    @Test
    void rejectsNonceReplayWithoutTouchingInbox() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        doThrow(new PaymentExceptions.InvalidCallbackSignatureException("回调 nonce 重放"))
                .when(nonces).consume(nonce, NOW);

        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
        verifyNoInteractions(inbox);
    }

    @Test
    void rejectsBadSignatureWithoutConsumingNonceOrTouchingInbox() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);

        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> service.accept(timestamp, nonce, "0".repeat(64), payload));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> service.accept(timestamp, nonce, null, payload));
        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> service.accept(timestamp, null,
                        HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload), payload));
        verifyNoInteractions(nonces);
        verifyNoInteractions(inbox);
    }

    @Test
    void rejectsStaleTimestampWithoutConsumingNonceOrTouchingInbox() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String staleTimestamp = String.valueOf(NOW - 1000);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, staleTimestamp, nonce, payload);

        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> service.accept(staleTimestamp, nonce, signature, payload));
        verifyNoInteractions(nonces);
        verifyNoInteractions(inbox);
    }

    @Test
    void mapsNonceStorageFailureToUnavailable() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        doThrow(new DataAccessResourceFailureException("db down"))
                .when(nonces).consume(nonce, NOW);

        assertThrows(PaymentCallbackExceptions.CallbackStorageUnavailableException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
        verifyNoInteractions(inbox);
    }

    @Test
    void mapsNonceTransactionFailureToUnavailable() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        doThrow(new CannotCreateTransactionException("no connection"))
                .when(nonces).consume(nonce, NOW);

        assertThrows(PaymentCallbackExceptions.CallbackStorageUnavailableException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
        verifyNoInteractions(inbox);
    }

    @Test
    void mapsInboxStorageFailureToUnavailable() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        when(inbox.accept(any())).thenThrow(new DataAccessResourceFailureException("db down"));

        assertThrows(PaymentCallbackExceptions.CallbackStorageUnavailableException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
        verify(nonces).consume(nonce, NOW);
    }

    @Test
    void mapsInboxDuplicateKeyToConflictInsteadOfUnavailable() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        when(inbox.accept(any())).thenThrow(new DuplicateKeyException("dup"));

        PaymentCallbackExceptions.CallbackConflictException conflict = assertThrows(
                PaymentCallbackExceptions.CallbackConflictException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
        assertEquals("回调记录并发冲突，请重试", conflict.getMessage());
    }

    @Test
    void mapsInboxDataIntegrityViolationToBadRequest() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        when(inbox.accept(any())).thenThrow(new DataIntegrityViolationException("data too long"));

        assertThrows(IllegalArgumentException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
    }

    @Test
    void mapsTransientInboxContentionAfterServiceRetriesToUnavailable() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        when(inbox.accept(any())).thenThrow(
                new DeadlockLoserDataAccessException("deadlock", new IllegalStateException("victim")));

        assertThrows(PaymentCallbackExceptions.CallbackStorageUnavailableException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
    }

    @Test
    void doesNotMisreportUnexpectedDataAccessFailureAsUnavailable() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        DataRetrievalFailureException failure = new DataRetrievalFailureException("unexpected");
        when(inbox.accept(any())).thenThrow(failure);

        DataRetrievalFailureException thrown = assertThrows(DataRetrievalFailureException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
        assertSame(failure, thrown);
    }

    @Test
    void mapsNonceDuplicateKeyToReplayRejection() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        doThrow(new DuplicateKeyException("dup")).when(nonces).consume(nonce, NOW);

        PaymentExceptions.InvalidCallbackSignatureException replay = assertThrows(
                PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
        assertEquals("回调 nonce 重放", replay.getMessage());
        verifyNoInteractions(inbox);
    }

    @Test
    void mapsNonceDataIntegrityViolationToInvalidSignature() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        doThrow(new DataIntegrityViolationException("too long")).when(nonces).consume(nonce, NOW);

        assertThrows(PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
        verifyNoInteractions(inbox);
    }

    @Test
    void doesNotMisreportUnexpectedNonceDataAccessFailureAsUnavailable() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        DataRetrievalFailureException failure = new DataRetrievalFailureException("unexpected");
        doThrow(failure).when(nonces).consume(nonce, NOW);

        DataRetrievalFailureException thrown = assertThrows(DataRetrievalFailureException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
        assertSame(failure, thrown);
        verifyNoInteractions(inbox);
    }

    @Test
    void propagatesConflictFromInbox() {
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "SUCCESS", null)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        PaymentCallbackExceptions.CallbackConflictException conflict =
                new PaymentCallbackExceptions.CallbackConflictException("同一回调键的负载摘要不一致");
        when(inbox.accept(any())).thenThrow(conflict);

        PaymentCallbackExceptions.CallbackConflictException thrown = assertThrows(
                PaymentCallbackExceptions.CallbackConflictException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
        assertSame(conflict, thrown);
    }

    @Test
    void rejectsInvalidPayloadsAfterConsumingNonce() {
        List<String> invalidPayloads = List.of(
                "not-json",
                "[]",
                "{}",
                "{\"paymentNo\":\"PAY-1\",\"externalTxnId\":\"MPTXN-1\",\"amountCents\":1000}",
                "{\"paymentNo\":\"PAY-1\",\"externalTxnId\":\"MPTXN-1\",\"amountCents\":0,"
                        + "\"status\":\"SUCCESS\"}",
                "{\"paymentNo\":\"PAY-1\",\"externalTxnId\":\"MPTXN-1\",\"amountCents\":-5,"
                        + "\"status\":\"SUCCESS\"}",
                "{\"paymentNo\":\"PAY-1\",\"externalTxnId\":\"MPTXN-1\",\"amountCents\":\"1000\","
                        + "\"status\":\"SUCCESS\"}",
                "{\"paymentNo\":\"PAY-1\",\"externalTxnId\":\"MPTXN-1\",\"amountCents\":1000,"
                        + "\"status\":\"PAID\"}",
                "{\"paymentNo\":\"\",\"externalTxnId\":\"MPTXN-1\",\"amountCents\":1000,"
                        + "\"status\":\"SUCCESS\"}",
                "{\"paymentNo\":\"PAY-1\",\"externalTxnId\":\"\",\"amountCents\":1000,"
                        + "\"status\":\"SUCCESS\"}",
                "{\"paymentNo\":\"" + "P".repeat(65) + "\",\"externalTxnId\":\"MPTXN-1\","
                        + "\"amountCents\":1000,\"status\":\"SUCCESS\"}",
                "{\"paymentNo\":\"PAY-1\",\"externalTxnId\":\"" + "T".repeat(129) + "\","
                        + "\"amountCents\":1000,\"status\":\"SUCCESS\"}",
                "{\"paymentNo\":123,\"externalTxnId\":\"MPTXN-1\",\"amountCents\":1000,"
                        + "\"status\":\"SUCCESS\"}");
        int index = 0;
        for (String body : invalidPayloads) {
            String nonce = "nonce-invalid-" + String.format("%04d", index++);
            String timestamp = String.valueOf(NOW);
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
            assertThrows(IllegalArgumentException.class,
                    () -> service.accept(timestamp, nonce, signature, payload), body);
        }
        verify(nonces, times(invalidPayloads.size())).consume(anyString(), anyLong());
        verifyNoInteractions(inbox);
    }

    @Test
    void rejectsSignedEmptyBodyAfterConsumingNonce() {
        byte[] payload = new byte[0];
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);

        assertThrows(IllegalArgumentException.class,
                () -> service.accept(timestamp, nonce, signature, payload));
        verify(nonces).consume(nonce, NOW);
        verify(inbox, never()).accept(any());
    }

    @Test
    void trimsOversizedReasonToColumnLimit() {
        String longReason = "r".repeat(600);
        byte[] payload = callbackBody("PAY-1", "MPTXN-1", 1000, "FAILED", longReason)
                .getBytes(StandardCharsets.UTF_8);
        String nonce = "nonce-0123456789abcdef";
        String timestamp = String.valueOf(NOW);
        String signature = HmacSigner.sign(SECRET, "POST", TARGET, timestamp, nonce, payload);
        when(inbox.accept(any())).thenReturn(
                new PaymentCallbackInboxService.InboxAcceptResult(1L, false, "RECEIVED"));

        service.accept(timestamp, nonce, signature, payload);

        ArgumentCaptor<PaymentCallbackInboxEntry> captor =
                ArgumentCaptor.forClass(PaymentCallbackInboxEntry.class);
        verify(inbox).accept(captor.capture());
        assertEquals(500, captor.getValue().reason().length());
        assertEquals("FAILED", captor.getValue().callbackStatus());
    }

    private static String callbackBody(String paymentNo, String externalTxnId, long amountCents,
                                       String status, String reason) {
        return "{\"eventId\":\"MPEVT-1\",\"eventType\":\"PAYMENT_SUCCEEDED\",\"paymentNo\":\""
                + paymentNo + "\",\"externalTxnId\":\"" + externalTxnId + "\",\"amountCents\":"
                + amountCents + ",\"status\":\"" + status + "\",\"reason\":"
                + (reason == null ? "null" : "\"" + reason + "\"")
                + ",\"occurredAt\":\"2026-12-16T05:30:00.123Z\"}";
    }
}
