package com.bookfriend.foundation.core.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class DataRetentionJobTest {

    @Test
    void deletesOldRowsInBatchesAndRecordsMetrics() {
        Clock clock = Clock.fixed(Instant.parse("2026-01-10T00:00:00Z"), ZoneOffset.UTC);
        LocalDateTime now = LocalDateTime.now(clock);
        DataRetentionMapper mapper = mock(DataRetentionMapper.class);
        when(mapper.deletePublishedOutbox(now.minusDays(7), 500)).thenReturn(2);
        when(mapper.deleteConsumedEvents(now.minusDays(14), 500)).thenReturn(0);
        when(mapper.deleteAudit(now.minusDays(90), 500)).thenReturn(1);
        when(mapper.deleteReconReports(now.minusDays(90), 500)).thenReturn(0);
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        DataRetentionJob job = new DataRetentionJob(mapper, metrics, clock, 7, 14, 90, 90, 500);

        assertEquals(3, job.runOnce());
        verify(mapper).deletePublishedOutbox(now.minusDays(7), 500);
        verify(mapper).deleteConsumedEvents(now.minusDays(14), 500);
        verify(mapper).deleteAudit(now.minusDays(90), 500);
        verify(mapper).deleteReconReports(now.minusDays(90), 500);
        assertEquals(2.0, metrics.counter("retention_deleted_total", "table", "outbox").count());
        assertEquals(1.0, metrics.counter("retention_deleted_total", "table", "audit").count());
    }
}
