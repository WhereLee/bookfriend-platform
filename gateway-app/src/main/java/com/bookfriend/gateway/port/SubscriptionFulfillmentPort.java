package com.bookfriend.gateway.port;

import java.time.Instant;

/** Subscription/grant fulfilment operations invoked by payment after an order is paid. */
public interface SubscriptionFulfillmentPort {

    void grantPackForOrder(long userId, long includedMicros, String orderNo, long paymentOrderId);

    void activatePaidPlan(
            long userId, String planCode, long includedMicros, String orderNo, long paymentOrderId, String agreementNo);

    boolean renewByPaidOrder(
            long userId,
            String planCode,
            long includedMicros,
            String orderNo,
            long paymentOrderId,
            Instant orderCreatedAt);

    boolean isCurrentPeriodOrder(long userId, Instant paidAt);

    boolean expirePeriodFundedBy(long userId, Instant orderPaidAt, Instant now);
}
