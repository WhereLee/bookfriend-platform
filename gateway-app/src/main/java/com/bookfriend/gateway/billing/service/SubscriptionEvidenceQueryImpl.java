package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.SubscriptionRow;
import com.bookfriend.gateway.port.SubscriptionEvidenceQuery;
import org.springframework.stereotype.Service;

/** Billing-owned adapter for {@link SubscriptionEvidenceQuery}. */
@Service
public class SubscriptionEvidenceQueryImpl implements SubscriptionEvidenceQuery {

    private final SubscriptionMapper subscriptionMapper;

    public SubscriptionEvidenceQueryImpl(SubscriptionMapper subscriptionMapper) {
        this.subscriptionMapper = subscriptionMapper;
    }

    @Override
    public SubscriptionSnapshot latest(long userId) {
        SubscriptionRow row = subscriptionMapper.selectLatestByUserId(userId);
        if (row == null) {
            return null;
        }
        return new SubscriptionSnapshot(
                row.getId(),
                row.getStatus(),
                row.isAutoRenew(),
                row.getPeriodStart(),
                row.getPeriodEnd(),
                row.getPendingPlanId());
    }
}
