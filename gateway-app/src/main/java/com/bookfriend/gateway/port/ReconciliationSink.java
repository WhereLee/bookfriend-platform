package com.bookfriend.gateway.port;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Write-side port for reconciliation runs/items. Domains that discover a discrepancy (payment)
 * record it through this sink instead of importing reconciliation mappers. Implemented by reconciliation.
 */
public interface ReconciliationSink {

    /** Ensures the run row exists and returns its id. */
    long ensureRun(String kind, LocalDate bizDate, Instant now);

    int countOpenItems(long runId, String orderNo, String type);

    int countByDedupe(long runId, String dedupeKey);

    void insertItem(NewReconItem item);

    record NewReconItem(
            long runId,
            String kind,
            String requestId,
            String orderNo,
            long localMicros,
            long externalMicros,
            long diffMicros,
            String type,
            String status,
            String note,
            Instant now,
            String dedupeKey) {}
}
