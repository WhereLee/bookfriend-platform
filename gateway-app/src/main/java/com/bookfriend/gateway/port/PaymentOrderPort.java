package com.bookfriend.gateway.port;

import java.time.Instant;

/**
 * Payment-order persistence operations needed by billing renewal flows (implemented by payment).
 * Order numbers, the channel name and the default prepay expiry stay payment-owned details.
 */
public interface PaymentOrderPort {

    OrderView findLatestByIdempotencyKey(long userId, String idempotencyKey);

    /** Inserts a {@code CREATED} order; a {@code null} expireAt uses the configured order TTL. */
    OrderView createOrder(NewOrder order);

    OrderView findByOrderNo(String orderNo);

    OrderView findOpenRenewal(long userId, Instant now);

    void markPaying(String orderNo, String channelTradeNo, String payUrl, Instant now);

    void closeOpenRenewals(long userId, Instant now);

    record NewOrder(
            long userId,
            String productType,
            String purpose,
            String productCode,
            long amountFen,
            long includedMicros,
            String idempotencyKey,
            Instant expireAt,
            Instant now) {}

    record OrderView(
            long id,
            String orderNo,
            long userId,
            String productType,
            String purpose,
            String productCode,
            long amountFen,
            long includedMicros,
            String status,
            String payUrl,
            Instant expireAt,
            Instant paidAt,
            Instant createdAt) {}
}
