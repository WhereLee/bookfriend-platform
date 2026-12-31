package com.bookfriend.gateway.wallet.model;

/**
 * Outcome of a settle attempt.
 *
 * @param outcome {@code SETTLED} when this call charged the hold, {@code ALREADY_CLOSED} when the hold
 *     was already settled/released/expired (idempotent replay or late usage)
 * @param holdStatus terminal status observed on the hold when already closed, else {@code SETTLED}
 */
public record SettlementResult(String outcome, String holdStatus) {

    public static final String OUTCOME_SETTLED = "SETTLED";
    public static final String OUTCOME_ALREADY_CLOSED = "ALREADY_CLOSED";

    public boolean settled() {
        return OUTCOME_SETTLED.equals(outcome);
    }
}
