package com.bookfriend.gateway.port;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Read-only reconciliation views for ops (reconciliation implements): overview aggregates plus
 * keyset-paginated runs/items. Returns reconciliation-owned view records instead of persistence
 * rows so callers (admin) never depend on {@code reconciliation.model}.
 */
public interface OpsReconQuery {

    /** Count of still-OPEN items per kind; kinds without open items are absent from the map. */
    Map<String, Long> countOpenByKind();

    /** Creation time of the oldest still-OPEN item, or {@code null} when none is open. */
    Instant oldestOpenCreatedAt();

    /** OPS-14: keyset-paginated run list (id descending) with an explicit page shape. */
    Page<RunView> listRuns(String kind, LocalDate bizDate, Long beforeId, Integer limit);

    /** OPS-14: keyset-paginated diff list; queries {@code size + 1} to compute {@code nextBeforeId}. */
    Page<ItemView> listItems(
            String kind,
            String status,
            String type,
            String requestId,
            String orderNo,
            Long runId,
            Long beforeId,
            Integer limit);

    /** One diff item; throws 404 when it does not exist. */
    ItemView getItem(long itemId);

    record RunView(Long id, String kind, LocalDate bizDate, String status, Instant startedAt, Instant finishedAt) {}

    record ItemView(
            Long id,
            Long runId,
            String kind,
            String requestId,
            String orderNo,
            Long channelId,
            long localMicros,
            long externalMicros,
            long diffMicros,
            String type,
            String status,
            Long resolvedBy,
            String note,
            Instant createdAt,
            Instant resolvedAt) {}

    /** OPS-14: keyset page shape shared by run and item listings. */
    record Page<T>(List<T> items, Long nextBeforeId) {}
}
