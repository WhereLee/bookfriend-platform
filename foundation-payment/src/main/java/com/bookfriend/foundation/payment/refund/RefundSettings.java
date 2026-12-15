package com.bookfriend.foundation.payment.refund;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class RefundSettings {

    private final long queryIntervalMs;
    private final long queryMaxBackoffMs;
    private final long leaseSeconds;
    private final long waitMs;
    private final int unknownAlertAfterMinutes;
    private final int batchSize;

    @Autowired
    public RefundSettings(
            @Value("${bookfriend.payment.refund.query-interval-ms:2000}") long queryIntervalMs,
            @Value("${bookfriend.payment.refund.query-max-backoff-ms:60000}") long queryMaxBackoffMs,
            @Value("${bookfriend.payment.refund.lease-seconds:30}") long leaseSeconds,
            @Value("${bookfriend.payment.refund.wait-ms:2000}") long waitMs,
            @Value("${bookfriend.payment.refund.unknown-alert-after-minutes:10}")
            int unknownAlertAfterMinutes,
            @Value("${bookfriend.payment.refund.batch-size:50}") int batchSize) {
        this.queryIntervalMs = Math.max(10L, queryIntervalMs);
        this.queryMaxBackoffMs = Math.max(this.queryIntervalMs, queryMaxBackoffMs);
        this.leaseSeconds = Math.max(1L, leaseSeconds);
        this.waitMs = Math.max(0L, waitMs);
        this.unknownAlertAfterMinutes = Math.max(0, unknownAlertAfterMinutes);
        this.batchSize = Math.max(1, Math.min(500, batchSize));
    }

    public long queryIntervalMs() {
        return queryIntervalMs;
    }

    public long queryMaxBackoffMs() {
        return queryMaxBackoffMs;
    }

    public long leaseSeconds() {
        return leaseSeconds;
    }

    public long waitMs() {
        return waitMs;
    }

    public int unknownAlertAfterMinutes() {
        return unknownAlertAfterMinutes;
    }

    public int batchSize() {
        return batchSize;
    }

    public static RefundSettings defaults() {
        return new RefundSettings(2000L, 60000L, 30L, 2000L, 10, 50);
    }
}
