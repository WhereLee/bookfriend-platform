package com.bookfriend.foundation.payment.callback;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.common.audit.AuditService;
import com.bookfriend.foundation.payment.domain.PaymentCallbackRecord;
import com.bookfriend.foundation.payment.persistence.PaymentCallbackMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PaymentCallbackAdminServiceTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final long TIMESTAMP = Instant.now(CLOCK).getEpochSecond();
    private static final String NONCE = "nonce-0123456789abcdef";
    private static final byte[] PAYLOAD =
            "{\"paymentNo\":\"PAY-5\"}".getBytes(StandardCharsets.UTF_8);
    private static final String SIGNATURE = "signature-0123456789abcdef";

    private PaymentCallbackMapper mapper;
    private AuditService audit;
    private JsonMapper json;
    private PaymentCallbackAdminService service;

    @BeforeEach
    void setUp() {
        mapper = mock(PaymentCallbackMapper.class);
        audit = mock(AuditService.class);
        json = JsonMapper.builder().build();
        service = new PaymentCallbackAdminService(mapper, audit, json, CLOCK);
    }

    @Test
    void searchesWithNormalizedFiltersAndPagination() {
        when(mapper.countAdmin("DEAD", "PAY-1")).thenReturn(3L);
        when(mapper.searchAdmin("DEAD", "PAY-1", 2, 0L))
                .thenReturn(List.of(record(5L, "PAY-1", "DEAD", true, 3),
                        record(4L, "PAY-1", "DEAD", true, 3)));

        PaymentCallbackAdminService.CallbackPage first =
                service.search(" dead ", " PAY-1 ", 0, 2);

        assertEquals(2, first.items().size());
        assertEquals(0, first.page());
        assertEquals(2, first.size());
        assertEquals(3L, first.total());
        assertEquals(2, first.totalPages());
        assertTrue(first.hasNext());
        verify(mapper).searchAdmin("DEAD", "PAY-1", 2, 0L);

        when(mapper.searchAdmin("DEAD", "PAY-1", 2, 2L))
                .thenReturn(List.of(record(3L, "PAY-1", "DEAD", true, 3)));
        PaymentCallbackAdminService.CallbackPage last = service.search("DEAD", "PAY-1", 1, 2);
        assertEquals(1, last.items().size());
        assertFalse(last.hasNext());
        assertEquals(2, last.totalPages());
    }

    @Test
    void searchesWithoutFiltersAndHandlesEmptyResult() {
        when(mapper.countAdmin(null, null)).thenReturn(0L);
        when(mapper.searchAdmin(null, null, 20, 0L)).thenReturn(List.of());

        PaymentCallbackAdminService.CallbackPage page = service.search(null, "  ", 0, 20);

        assertEquals(0, page.items().size());
        assertEquals(0L, page.total());
        assertEquals(0, page.totalPages());
        assertFalse(page.hasNext());
    }

    @Test
    void rejectsInvalidSearchParameters() {
        assertThrows(IllegalArgumentException.class, () -> service.search("UNKNOWN", null, 0, 20));
        assertThrows(IllegalArgumentException.class, () -> service.search(null, null, -1, 20));
        assertThrows(IllegalArgumentException.class, () -> service.search(null, null, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> service.search(null, null, 0, 101));
        verifyNoInteractions(mapper);
    }

    @Test
    void returnsRecordByIdOrDefaultsToNotFound() {
        PaymentCallbackRecord dead = record(5L, "PAY-5", "DEAD", true, 3);
        when(mapper.findAdminById(5L)).thenReturn(dead);
        assertSame(dead, service.get(5L));

        when(mapper.findAdminById(99L)).thenReturn(null);
        assertThrows(PaymentCallbackExceptions.CallbackNotFoundException.class,
                () -> service.get(99L));
    }

    @Test
    void replayResetsDeadRecordAndWritesAudit() throws Exception {
        PaymentCallbackRecord dead = record(5L, "PAY-5", "DEAD", true, 3);
        PaymentCallbackRecord reset = record(5L, "PAY-5", "RETRY", true, 0);
        when(mapper.lockById(5L)).thenReturn(dead);
        when(mapper.replay(5L, NOW)).thenReturn(1);
        when(mapper.findAdminById(5L)).thenReturn(reset);

        PaymentCallbackRecord result = service.replay(5L, " 人工重放 ", 9L);

        assertEquals("RETRY", result.status());
        assertEquals(0, result.attemptCount());
        verify(mapper).replay(5L, NOW);
        ArgumentCaptor<String> detailCaptor = ArgumentCaptor.forClass(String.class);
        verify(audit).append(eq("ADMIN"), eq(9L), eq("CALLBACK_REPLAY"),
                eq("payment_callback"), eq(5L), detailCaptor.capture());
        JsonNode detail = json.readTree(detailCaptor.getValue());
        assertEquals(5L, detail.get("callbackId").asLong());
        assertEquals("PAY-5", detail.get("paymentNo").asString());
        assertEquals("MPTXN-5", detail.get("externalTxnId").asString());
        assertEquals("DEAD", detail.get("oldStatus").asString());
        assertEquals(3L, detail.get("oldAttemptCount").asLong());
        assertEquals("人工重放", detail.get("reason").asString());
    }

    @Test
    void replayAllowsNullReasonAndTruncatesLongReasonInAudit() throws Exception {
        PaymentCallbackRecord dead = record(5L, "PAY-5", "DEAD", true, 3);
        PaymentCallbackRecord reset = record(5L, "PAY-5", "RETRY", true, 0);
        when(mapper.lockById(5L)).thenReturn(dead);
        when(mapper.replay(5L, NOW)).thenReturn(1);
        when(mapper.findAdminById(5L)).thenReturn(reset);

        service.replay(5L, null, 9L);
        service.replay(5L, "r".repeat(600), 9L);

        ArgumentCaptor<String> detailCaptor = ArgumentCaptor.forClass(String.class);
        verify(audit, org.mockito.Mockito.times(2)).append(eq("ADMIN"), eq(9L),
                eq("CALLBACK_REPLAY"), eq("payment_callback"), eq(5L), detailCaptor.capture());
        JsonNode first = json.readTree(detailCaptor.getAllValues().get(0));
        assertTrue(first.get("reason").isNull());
        JsonNode second = json.readTree(detailCaptor.getAllValues().get(1));
        assertEquals(500, second.get("reason").asString().length());
    }

    @Test
    void replayMissingRecordReturnsNotFoundWithoutAudit() {
        when(mapper.lockById(99L)).thenReturn(null);

        assertThrows(PaymentCallbackExceptions.CallbackNotFoundException.class,
                () -> service.replay(99L, "reason", 9L));
        verify(mapper, never()).replay(anyLong(), any());
        verifyNoInteractions(audit);
    }

    @Test
    void replayRejectsNonDeadRecordWithoutAudit() {
        when(mapper.lockById(5L)).thenReturn(record(5L, "PAY-5", "PROCESSED", true, 1));

        PaymentCallbackExceptions.CallbackConflictException conflict = assertThrows(
                PaymentCallbackExceptions.CallbackConflictException.class,
                () -> service.replay(5L, "reason", 9L));
        assertTrue(conflict.getMessage().contains("仅 DEAD 状态"));
        verify(mapper, never()).replay(anyLong(), any());
        verifyNoInteractions(audit);
    }

    @Test
    void replayRejectsLegacyUnverifiedRecordWithoutAudit() {
        when(mapper.lockById(5L)).thenReturn(record(5L, "PAY-5", "DEAD", false, 0));

        PaymentCallbackExceptions.CallbackConflictException conflict = assertThrows(
                PaymentCallbackExceptions.CallbackConflictException.class,
                () -> service.replay(5L, "reason", 9L));
        assertTrue(conflict.getMessage().contains("未验签"));
        verify(mapper, never()).replay(anyLong(), any());
        verifyNoInteractions(audit);
    }

    @Test
    void replayConflictWhenConditionalUpdateLosesRace() {
        when(mapper.lockById(5L)).thenReturn(record(5L, "PAY-5", "DEAD", true, 3));
        when(mapper.replay(5L, NOW)).thenReturn(0);

        PaymentCallbackExceptions.CallbackConflictException conflict = assertThrows(
                PaymentCallbackExceptions.CallbackConflictException.class,
                () -> service.replay(5L, "reason", 9L));
        assertTrue(conflict.getMessage().contains("状态已变化"));
        verifyNoInteractions(audit);
    }

    private static PaymentCallbackRecord record(long id, String paymentNo, String status,
                                                boolean verified, int attemptCount) {
        boolean processed = "PROCESSED".equals(status);
        LocalDateTime processedAt = processed ? NOW : null;
        String lastError = "DEAD".equals(status) ? "PaymentConflictException: 回调金额不一致" : null;
        LocalDateTime nextAttemptAt = "RETRY".equals(status) ? NOW : null;
        return new PaymentCallbackRecord(id, paymentNo, "MPTXN-" + id, "a".repeat(64), SIGNATURE,
                NOW, processed, 1000L, "SUCCESS", null, PAYLOAD, verified, TIMESTAMP, NONCE,
                status, attemptCount, nextAttemptAt, null, null, lastError, processedAt, NOW);
    }
}
