package com.bookfriend.gateway.port;

import java.time.Instant;

/**
 * Read-only order/refund snapshots used by support (evidence pack, ownership checks, refund backing).
 * Implemented by the payment domain; callers never touch payment mappers or rows.
 */
public interface OrderEvidenceQuery {

    OrderSnapshot findOrder(String orderNo);

    RefundSnapshot findActiveRefund(String orderNo);

    /** Latest refund snapshot by refund number, or {@code null} when missing. */
    RefundSnapshot findRefund(String refundNo);

    record OrderSnapshot(
            String orderNo,
            long userId,
            String productType,
            String productCode,
            long amountFen,
            long includedMicros,
            String status,
            String channel,
            Instant createdAt,
            Instant paidAt) {}

    record RefundSnapshot(String refundNo, long amountFen, String status, String reason, Instant createdAt) {}
}
