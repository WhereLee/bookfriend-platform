package com.bookfriend.foundation.quota.domain;

import java.time.LocalDateTime;

public record PricingRuleAdmin(
        long id,
        String provider,
        String model,
        long inputCreditsPerK,
        long outputCreditsPerK,
        long reasoningCreditsPerK,
        long cachedCreditsPerK,
        LocalDateTime effectiveFrom,
        boolean active,
        LocalDateTime createdAt) {
}
