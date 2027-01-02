package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.port.OpsSubscriptionQuery;
import org.springframework.stereotype.Service;

/** Billing-owned adapter for {@link OpsSubscriptionQuery}. */
@Service
public class OpsSubscriptionQueryImpl implements OpsSubscriptionQuery {

    private final SubscriptionMapper subscriptionMapper;

    public OpsSubscriptionQueryImpl(SubscriptionMapper subscriptionMapper) {
        this.subscriptionMapper = subscriptionMapper;
    }

    @Override
    public long countActive() {
        return subscriptionMapper.countActive();
    }
}
