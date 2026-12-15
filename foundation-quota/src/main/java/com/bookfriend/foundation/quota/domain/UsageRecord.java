package com.bookfriend.foundation.quota.domain;

public record UsageRecord(long id, String reservationNo, long actualCredits, long unbilledCredits,
                          String requestHash) {
}
