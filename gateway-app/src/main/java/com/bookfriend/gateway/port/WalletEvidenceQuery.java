package com.bookfriend.gateway.port;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;

/** Read-only four-bucket wallet snapshot (wallet implements). */
public interface WalletEvidenceQuery {

    WalletSnapshot find(long userId);

    /** Batch lookup for list views: users without a wallet row are absent from the result map. */
    Map<Long, WalletSnapshot> snapshots(Collection<Long> userIds);

    record WalletSnapshot(
            long subBalanceMicros,
            long subHeldMicros,
            long packBalanceMicros,
            long packHeldMicros,
            Instant updatedAt) {}
}
