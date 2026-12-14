package com.bookfriend.foundation.quota.domain;

public record PricingRule(long id, String provider, String model, long inputCreditsPerK,
                          long outputCreditsPerK, long reasoningCreditsPerK,
                          long cachedCreditsPerK) {
}
