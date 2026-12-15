package com.bookfriend.foundation.payment.callback;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bookfriend.foundation.payment.persistence.PaymentCallbackMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

class PaymentCallbackInboxMetricsTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);

    private PaymentCallbackMapper mapper;
    private SimpleMeterRegistry registry;
    private PaymentCallbackInboxMetrics metrics;

    @BeforeEach
    void setUp() {
        mapper = mock(PaymentCallbackMapper.class);
        registry = new SimpleMeterRegistry();
        metrics = new PaymentCallbackInboxMetrics(registry, mapper, CLOCK);
    }

    @Test
    void registersCountersAndGaugesAtStartup() {
        assertEquals(0.0, counter("payment_callback_inbox_received_total"));
        assertEquals(0.0, counter("payment_callback_inbox_processed_total"));
        assertEquals(0.0, counter("payment_callback_inbox_retry_total"));
        assertEquals(0.0, counter("payment_callback_inbox_dead_total"));
        assertEquals(0.0, gauge("payment_callback_inbox_oldest_age_seconds"));
        assertEquals(0.0, gauge("bookfriend_payment_callback_inbox_pending"));
        assertEquals(0.0, gauge("bookfriend_payment_callback_inbox_dead"));
    }

    @Test
    void incrementsCounters() {
        metrics.received();
        metrics.processed();
        metrics.retry();
        metrics.dead();
        metrics.dead(2);
        metrics.dead(0);

        assertEquals(1.0, counter("payment_callback_inbox_received_total"));
        assertEquals(1.0, counter("payment_callback_inbox_processed_total"));
        assertEquals(1.0, counter("payment_callback_inbox_retry_total"));
        assertEquals(3.0, counter("payment_callback_inbox_dead_total"));
    }

    @Test
    void refreshesGaugesFromVerifiedRowsOnlyQueries() {
        when(mapper.findOldestPendingReceivedAt()).thenReturn(NOW.minusSeconds(120));
        when(mapper.countPending()).thenReturn(3L);
        when(mapper.countDead()).thenReturn(2L);

        metrics.refreshGauges();

        assertEquals(120.0, gauge("payment_callback_inbox_oldest_age_seconds"));
        assertEquals(3.0, gauge("bookfriend_payment_callback_inbox_pending"));
        assertEquals(2.0, gauge("bookfriend_payment_callback_inbox_dead"));
    }

    @Test
    void reportsZeroAgeWhenNothingPending() {
        when(mapper.findOldestPendingReceivedAt()).thenReturn(null);
        when(mapper.countPending()).thenReturn(0L);
        when(mapper.countDead()).thenReturn(0L);

        metrics.refreshGauges();

        assertEquals(0.0, gauge("payment_callback_inbox_oldest_age_seconds"));
        assertEquals(0.0, gauge("bookfriend_payment_callback_inbox_pending"));
        assertEquals(0.0, gauge("bookfriend_payment_callback_inbox_dead"));
    }

    @Test
    void clampsFutureReceivedAtToZeroAge() {
        when(mapper.findOldestPendingReceivedAt()).thenReturn(NOW.plusSeconds(30));
        when(mapper.countPending()).thenReturn(1L);

        metrics.refreshGauges();

        assertEquals(0.0, gauge("payment_callback_inbox_oldest_age_seconds"));
        assertEquals(1.0, gauge("bookfriend_payment_callback_inbox_pending"));
    }

    @Test
    void keepsLastKnownGaugeValuesWhenRefreshFails() {
        when(mapper.findOldestPendingReceivedAt()).thenReturn(NOW.minusSeconds(45));
        when(mapper.countPending()).thenReturn(4L);
        when(mapper.countDead()).thenReturn(1L);
        metrics.refreshGauges();
        assertEquals(45.0, gauge("payment_callback_inbox_oldest_age_seconds"));

        when(mapper.findOldestPendingReceivedAt())
                .thenThrow(new DataAccessResourceFailureException("db down"));

        assertDoesNotThrow(() -> metrics.refreshGauges());
        assertEquals(45.0, gauge("payment_callback_inbox_oldest_age_seconds"));
        assertEquals(4.0, gauge("bookfriend_payment_callback_inbox_pending"));
        assertEquals(1.0, gauge("bookfriend_payment_callback_inbox_dead"));
    }

    private double counter(String name) {
        return registry.get(name).counter().count();
    }

    private double gauge(String name) {
        return registry.get(name).gauge().value();
    }
}
