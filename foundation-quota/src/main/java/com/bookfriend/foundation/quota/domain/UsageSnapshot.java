package com.bookfriend.foundation.quota.domain;

public record UsageSnapshot(long id, String reservationNo, String outcome, long promptTokens,
                            long completionTokens, long reasoningTokens, long cachedTokens,
                            long cacheMissTokens, int llmCalls, int toolCalls, int webCalls,
                            long actualCredits, long unbilledCredits, long writtenOffCredits,
                            String source, String sourceRequestId) {

    public boolean zeroUsageCancelled() {
        return "CANCELLED".equals(outcome) && promptTokens == 0 && completionTokens == 0
                && reasoningTokens == 0 && cachedTokens == 0 && cacheMissTokens == 0
                && llmCalls == 0 && toolCalls == 0 && webCalls == 0 && actualCredits == 0
                && unbilledCredits == 0 && writtenOffCredits == 0;
    }
}
