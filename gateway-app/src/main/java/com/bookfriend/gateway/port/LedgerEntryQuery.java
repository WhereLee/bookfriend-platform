package com.bookfriend.gateway.port;

import java.time.Instant;
import java.util.List;

/** Read-only reader-scoped ledger entry views (wallet implements). */
public interface LedgerEntryQuery {

    /** Keyset page (id descending): at most {@code limit} items plus the next cursor. */
    Page pageForUser(long userId, Long beforeId, int limit);

    /** Most recent entries (newest first, capped at {@code limit}) for CSV export. */
    List<Entry> recentForUser(long userId, int limit);

    record Entry(
            long id,
            String entryGroup,
            String accountType,
            String entryType,
            long amountMicros,
            String requestId,
            String refundNo,
            String note,
            Instant createdAt) {}

    record Page(List<Entry> items, Long nextBeforeId) {}
}
