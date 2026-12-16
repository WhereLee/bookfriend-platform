package com.bookfriend.foundation.quota.domain;

import java.time.LocalDateTime;

public record UnbilledUserSummary(long userId, long outstandingCredits,
                                  long reservationCredits, long postpaidCredits,
                                  long writtenOffCredits, int itemCount,
                                  LocalDateTime oldestCreatedAt, long creditLimitCredits) {
}
