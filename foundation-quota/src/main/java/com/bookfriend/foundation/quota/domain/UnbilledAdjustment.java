package com.bookfriend.foundation.quota.domain;

import java.time.LocalDateTime;

public record UnbilledAdjustment(long id, String batchKey, long userId, long amountCredits,
                                String reason, long operatorId, String detailJson,
                                LocalDateTime createdAt) {
}
