package com.bookfriend.gateway.port;

import java.time.Instant;

/**
 * Ops-facing manual wallet-adjustment entry (implemented by wallet). Uses the string bucket code
 * ({@value #BUCKET_SUBSCRIPTION} / {@value #BUCKET_PACK}) so ops never imports wallet's
 * {@code Bucket} enum; invalid codes are rejected with 400.
 */
public interface WalletAdjustmentPort {

    String BUCKET_SUBSCRIPTION = "SUBSCRIPTION";
    String BUCKET_PACK = "PACK";

    /** Books a balanced ledger adjustment pair and returns the ledger entry group. */
    String adjust(long userId, String bucketCode, long deltaMicros, String reason, long operatorUserId);

    /** Absolute adjustment volume booked since {@code from} (daily-limit check). */
    long adjustmentsSince(Instant from);
}
