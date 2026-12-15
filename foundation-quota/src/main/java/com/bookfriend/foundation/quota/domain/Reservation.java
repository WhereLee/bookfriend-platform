package com.bookfriend.foundation.quota.domain;

import java.time.LocalDateTime;

public record Reservation(long id, String reservationNo, long userId, String sessionId,
                          String clientMessageId, String jobType, long reservedCredits,
                          long actualCredits, long unbilledCredits, String status,
                          String usageJson, String idempotencyKey, LocalDateTime expiresAt,
                          LocalDateTime settledAt, LocalDateTime createdAt,
                          Long pricingRuleId, Long inputCreditsPerK, Long outputCreditsPerK,
                          Long reasoningCreditsPerK, Long cachedCreditsPerK,
                          String requestHash, LocalDateTime leaseStartedAt,
                          LocalDateTime maxLeaseAt, int renewCount) {
}
