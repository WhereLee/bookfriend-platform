package com.bookfriend.gateway.port;

/** Records usage-related reconciliation discrepancies for the request path (reconciliation implements). */
public interface UsageDiffRecorder {

    void recordLateUsage(String requestId, long userId, long costMicros, String note);

    void recordSettleInvariantViolation(String requestId, long userId, long costMicros, String note);
}
