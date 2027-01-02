package com.bookfriend.gateway.port;

import java.time.Instant;
import java.util.Map;

/** Read-only reconciliation aggregates for the ops overview (reconciliation implements). */
public interface OpsReconQuery {

    /** Count of still-OPEN items per kind; kinds without open items are absent from the map. */
    Map<String, Long> countOpenByKind();

    /** Creation time of the oldest still-OPEN item, or {@code null} when none is open. */
    Instant oldestOpenCreatedAt();
}
