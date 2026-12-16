package com.bookfriend.foundation.quota.domain;

import java.time.LocalDateTime;

public record UnbilledItem(String kind, String reservationNo, long unbilledCredits,
                           LocalDateTime createdAt) {
}
