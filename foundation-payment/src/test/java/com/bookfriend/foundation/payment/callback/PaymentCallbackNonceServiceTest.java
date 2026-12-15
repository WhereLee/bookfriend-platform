package com.bookfriend.foundation.payment.callback;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.payment.service.PaymentExceptions;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;

class PaymentCallbackNonceServiceTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final long TIMESTAMP = Instant.now(CLOCK).getEpochSecond();
    private static final String NONCE = "nonce-0123456789abcdef";

    private PaymentCallbackNonceMapper mapper;
    private PaymentCallbackNonceService service;
    private PaymentCallbackNonceCleanupJob cleanupJob;

    @BeforeEach
    void setUp() {
        mapper = mock(PaymentCallbackNonceMapper.class);
        service = new PaymentCallbackNonceService(mapper, CLOCK, 300);
        cleanupJob = new PaymentCallbackNonceCleanupJob(mapper, CLOCK, 600);
    }

    @Test
    void storesNonceWithExpiryDerivedFromTimestampAndSkew() {
        service.consume(NONCE, TIMESTAMP);

        verify(mapper).insert(NONCE, NOW.plusSeconds(300), NOW);
    }

    @Test
    void mapsUniqueConflictToReplayRejection() {
        when(mapper.insert(any(), any(), any())).thenThrow(new DuplicateKeyException("dup"));

        PaymentExceptions.InvalidCallbackSignatureException replay = assertThrows(
                PaymentExceptions.InvalidCallbackSignatureException.class,
                () -> service.consume(NONCE, TIMESTAMP));
        assertEquals("回调 nonce 重放", replay.getMessage());
    }

    @Test
    void propagatesStorageFailure() {
        when(mapper.insert(any(), any(), any()))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        assertThrows(DataAccessResourceFailureException.class,
                () -> service.consume(NONCE, TIMESTAMP));
    }

    @Test
    void clampsNegativeSkewToZeroWhenComputingExpiry() {
        PaymentCallbackNonceService zeroSkew = new PaymentCallbackNonceService(mapper, CLOCK, -5);

        zeroSkew.consume(NONCE, TIMESTAMP);

        verify(mapper).insert(NONCE, NOW, NOW);
    }

    @Test
    void cleanupDeletesNoncesOlderThanRetentionWindow() {
        when(mapper.deleteExpired(NOW.minusSeconds(600))).thenReturn(3);

        cleanupJob.cleanup();

        verify(mapper).deleteExpired(NOW.minusSeconds(600));
    }

    @Test
    void cleanupSwallowsStorageFailures() {
        doThrow(new DataAccessResourceFailureException("db down"))
                .when(mapper).deleteExpired(any());

        assertDoesNotThrow(() -> cleanupJob.cleanup());
        verify(mapper).deleteExpired(NOW.minusSeconds(600));
    }
}
