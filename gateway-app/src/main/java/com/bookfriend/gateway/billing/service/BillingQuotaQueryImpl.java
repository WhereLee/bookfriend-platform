package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.billing.model.SubscriptionRow;
import com.bookfriend.gateway.port.BillingQuotaQuery;
import java.time.Clock;
import org.springframework.stereotype.Service;

/** Billing-owned adapter for {@link BillingQuotaQuery}. */
@Service
public class BillingQuotaQueryImpl implements BillingQuotaQuery {

    private final SubscriptionMapper subscriptionMapper;
    private final PlanMapper planMapper;
    private final Clock clock;

    public BillingQuotaQueryImpl(SubscriptionMapper subscriptionMapper, PlanMapper planMapper, Clock clock) {
        this.subscriptionMapper = subscriptionMapper;
        this.planMapper = planMapper;
        this.clock = clock;
    }

    @Override
    public QuotaSnapshot activeQuota(long userId) {
        SubscriptionRow subscription = subscriptionMapper.selectActiveByUserId(userId, clock.instant());
        if (subscription == null) {
            return null;
        }
        PlanRow plan = planMapper.selectById(subscription.getPlanId());
        return new QuotaSnapshot(
                subscription.getId(),
                plan == null ? "" : plan.getName(),
                plan == null ? 0L : plan.getIncludedMicros(),
                subscription.getPeriodStart(),
                subscription.getPeriodEnd());
    }
}
