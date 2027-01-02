package com.bookfriend.gateway.port;

import java.time.Instant;

/** Payment-side fulfilment entry for billing renewals (implemented by payment). */
public interface PaymentFulfillmentPort {

    /** Marks the order PAID and fulfils it; idempotent, returns {@code true} when newly fulfilled. */
    boolean onTradePaidFromQuery(
            String orderNo, String channelTradeNo, long amountFen, Instant paidAt, String source, String agreementNo);
}
