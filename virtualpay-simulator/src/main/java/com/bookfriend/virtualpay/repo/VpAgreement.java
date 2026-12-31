package com.bookfriend.virtualpay.repo;

import java.time.Instant;

/** Row model for {@code vp_agreements}: a signed auto-renew agreement owned by a merchant user. */
public record VpAgreement(
        long id,
        String agreementNo,
        String appId,
        String outUserId,
        String status,
        Instant createdAt,
        Instant cancelledAt) {

    public static final String SIGNED = "SIGNED";
    public static final String CANCELLED = "CANCELLED";
}
