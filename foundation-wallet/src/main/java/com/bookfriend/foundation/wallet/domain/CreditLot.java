package com.bookfriend.foundation.wallet.domain;

import java.time.LocalDateTime;

public record CreditLot(long id, long userId, long sourceOrderId, long grantedCredits,
                        long consumedCredits, long refundedCredits, String status,
                        LocalDateTime createdAt) {

    public long remaining() {
        return grantedCredits - consumedCredits - refundedCredits;
    }
}
