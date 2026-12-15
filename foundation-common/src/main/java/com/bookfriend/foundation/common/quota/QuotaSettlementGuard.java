package com.bookfriend.foundation.common.quota;

public interface QuotaSettlementGuard {

    boolean hasOpenReservations(long userId);
}
