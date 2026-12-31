package com.bookfriend.virtualpay.repo;

import java.time.Instant;

/** Row model for {@code vp_refund_trades}. */
public record VpRefund(
        long id,
        String refundNo,
        String tradeNo,
        String appId,
        String outRefundNo,
        long amountFen,
        String reason,
        String status,
        Instant createdAt,
        Instant finishedAt) {

    public static final String PROCESSING = "PROCESSING";
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";
}
