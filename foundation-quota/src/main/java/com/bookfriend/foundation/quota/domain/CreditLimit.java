package com.bookfriend.foundation.quota.domain;

import java.time.LocalDateTime;

public record CreditLimit(long userId, long creditLimitCredits, LocalDateTime updatedAt,
                          Long updatedBy) {
}
