package com.bookfriend.foundation.quota.domain;

import java.time.LocalDateTime;

public record UnbilledStats(long userCount, long totalOutstandingCredits,
                            LocalDateTime oldestCreatedAt) {
}
