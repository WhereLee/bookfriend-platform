package com.bookfriend.foundation.common.quota;

public interface QuotaSettlementGuard {

    boolean hasOpenReservations(long userId);

    default boolean hasOutstandingUnbilled(long userId) {
        return false;
    }

    default long outstandingUnbilledCredits(long userId) {
        return 0L;
    }

    default long collectUnbilledBestEffort(long userId) {
        return 0L;
    }
}
