package com.bookfriend.gateway.reconciliation.service;

import com.bookfriend.gateway.port.UsageDiffRecorder;
import org.springframework.stereotype.Service;

/** Reconciliation-owned adapter for {@link UsageDiffRecorder}. */
@Service
public class UsageDiffRecorderImpl implements UsageDiffRecorder {

    private final ReconciliationDiffService reconciliationDiffService;

    public UsageDiffRecorderImpl(ReconciliationDiffService reconciliationDiffService) {
        this.reconciliationDiffService = reconciliationDiffService;
    }

    @Override
    public void recordLateUsage(String requestId, long userId, long costMicros, String note) {
        reconciliationDiffService.recordLateUsage(requestId, userId, costMicros, note);
    }

    @Override
    public void recordSettleInvariantViolation(String requestId, long userId, long costMicros, String note) {
        reconciliationDiffService.recordSettleInvariantViolation(requestId, userId, costMicros, note);
    }
}
