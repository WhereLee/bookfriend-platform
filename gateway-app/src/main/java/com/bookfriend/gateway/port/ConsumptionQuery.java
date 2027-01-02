package com.bookfriend.gateway.port;

import java.time.Instant;

/** Read-only ledger aggregation over the wallet ledger (implemented by wallet). */
public interface ConsumptionQuery {

    /** Sum of CONSUMPTION entries on the subscription bucket of one user in {@code [from, to)}. */
    long subscriptionConsumption(long userId, Instant from, Instant to);

    /** Platform-wide consumption booked on the SYS_CONSUMPTION account in {@code [from, to)}. */
    long platformConsumption(Instant from, Instant to);
}
