package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.port.SubscriptionFulfillmentPort;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** Billing-owned adapter for {@link SubscriptionFulfillmentPort}. */
@Service
public class SubscriptionFulfillmentPortImpl implements SubscriptionFulfillmentPort {

    private final SubscriptionService subscriptionService;

    public SubscriptionFulfillmentPortImpl(SubscriptionService subscriptionService) {
        this.subscriptionService = subscriptionService;
    }

    @Override
    public void grantPackForOrder(long userId, long includedMicros, String orderNo, long paymentOrderId) {
        subscriptionService.grantPackForOrder(userId, includedMicros, orderNo, paymentOrderId);
    }

    @Override
    public void activatePaidPlan(
            long userId,
            String planCode,
            long includedMicros,
            String orderNo,
            long paymentOrderId,
            String agreementNo) {
        subscriptionService.activatePaidPlan(userId, planCode, includedMicros, orderNo, paymentOrderId, agreementNo);
    }

    @Override
    public boolean renewByPaidOrder(
            long userId,
            String planCode,
            long includedMicros,
            String orderNo,
            long paymentOrderId,
            Instant orderCreatedAt) {
        return subscriptionService.renewByPaidOrder(
                userId, planCode, includedMicros, orderNo, paymentOrderId, orderCreatedAt);
    }

    @Override
    public boolean isCurrentPeriodOrder(long userId, Instant paidAt) {
        return subscriptionService.isCurrentPeriodOrder(userId, paidAt);
    }

    @Override
    public boolean expirePeriodFundedBy(long userId, Instant orderPaidAt, Instant now) {
        return subscriptionService.expirePeriodFundedBy(userId, orderPaidAt, now);
    }
}
