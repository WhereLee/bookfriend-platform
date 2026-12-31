package com.bookfriend.virtualpay.repo;

import java.time.Instant;

/** Row model for {@code vp_trades}. */
public record VpTrade(
        long id,
        String tradeNo,
        String appId,
        String outTradeNo,
        long amountFen,
        String subject,
        String notifyUrl,
        String agreementOutUserId,
        String agreementNo,
        String status,
        Instant expireAt,
        Instant paidAt,
        Instant createdAt) {

    public static final String CREATED = "CREATED";
    public static final String PAID = "PAID";
    public static final String CLOSED = "CLOSED";
}
