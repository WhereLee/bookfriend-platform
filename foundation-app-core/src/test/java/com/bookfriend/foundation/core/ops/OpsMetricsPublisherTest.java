package com.bookfriend.foundation.core.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class OpsMetricsPublisherTest {

    @Test
    void mapsReconStatusWithoutTreatingNoneAsMismatch() {
        OpsSummaryMapper summary = mock(OpsSummaryMapper.class);
        when(summary.pendingOutbox()).thenReturn(2L);
        when(summary.deadOutbox()).thenReturn(1L);
        when(summary.consumedEvents()).thenReturn(5L);
        when(summary.latestReconOkEpochSeconds()).thenReturn(1_700_000_000L);
        when(summary.recentReconMismatchCount()).thenReturn(2L);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OpsMetricsPublisher publisher = new OpsMetricsPublisher(summary, registry);

        when(summary.latestReconStatus()).thenReturn("NONE");
        publisher.refresh();
        assertEquals(-1.0, registry.get("bookfriend_recon_ok").gauge().value());

        when(summary.latestReconStatus()).thenReturn("MISMATCH");
        publisher.refresh();
        assertEquals(0.0, registry.get("bookfriend_recon_ok").gauge().value());

        when(summary.latestReconStatus()).thenReturn("OK");
        publisher.refresh();
        assertEquals(1.0, registry.get("bookfriend_recon_ok").gauge().value());
        assertEquals(2.0, registry.get("bookfriend_outbox_new").gauge().value());
        assertEquals(1.0, registry.get("bookfriend_outbox_dead").gauge().value());
        assertEquals(5.0, registry.get("bookfriend_consumed_events").gauge().value());
        assertEquals(1_700_000_000.0,
                registry.get("bookfriend_recon_last_ok_timestamp_seconds").gauge().value());
        assertEquals(2.0, registry.get("bookfriend_recon_mismatch_24h").gauge().value());
    }
}
