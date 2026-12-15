package com.bookfriend.foundation.flashsale.domain;

import java.time.LocalDateTime;

public record Activity(long id, long productId, String name, int discountBp, int quota, int sold,
                       int perUserLimit, int paymentTimeoutMinutes, LocalDateTime startsAt,
                       LocalDateTime endsAt, String status, int version) {
}
