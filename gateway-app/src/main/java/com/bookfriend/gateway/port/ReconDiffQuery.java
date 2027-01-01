package com.bookfriend.gateway.port;

import java.time.Instant;
import java.util.List;

/** Read-only reconciliation diff lookup by requestId/orderNo (reconciliation implements). */
public interface ReconDiffQuery {

    List<ReconDiff> find(String requestId, String orderNo, int limit);

    record ReconDiff(
            long id,
            String kind,
            String type,
            String status,
            String requestId,
            String orderNo,
            long diffMicros,
            Instant createdAt) {}
}
