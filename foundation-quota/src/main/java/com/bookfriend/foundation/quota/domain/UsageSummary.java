package com.bookfriend.foundation.quota.domain;

public record UsageSummary(long totalReservations, long totalReservedCredits,
                           long totalActualCredits, long totalUnbilledCredits) {
}
