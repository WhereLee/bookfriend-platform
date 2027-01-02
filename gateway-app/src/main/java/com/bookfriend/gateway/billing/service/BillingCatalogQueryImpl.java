package com.bookfriend.gateway.billing.service;

import com.bookfriend.gateway.billing.mapper.CreditPackMapper;
import com.bookfriend.gateway.billing.mapper.PlanMapper;
import com.bookfriend.gateway.billing.mapper.SubscriptionMapper;
import com.bookfriend.gateway.billing.model.CreditPackRow;
import com.bookfriend.gateway.billing.model.PlanRow;
import com.bookfriend.gateway.port.BillingCatalogQuery;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/** Billing-owned adapter for {@link BillingCatalogQuery}. */
@Service
public class BillingCatalogQueryImpl implements BillingCatalogQuery {

    private static final String STATUS_ACTIVE = "ACTIVE";

    private final PlanMapper planMapper;
    private final CreditPackMapper creditPackMapper;
    private final SubscriptionMapper subscriptionMapper;
    private final Clock clock;

    public BillingCatalogQueryImpl(
            PlanMapper planMapper,
            CreditPackMapper creditPackMapper,
            SubscriptionMapper subscriptionMapper,
            Clock clock) {
        this.planMapper = planMapper;
        this.creditPackMapper = creditPackMapper;
        this.subscriptionMapper = subscriptionMapper;
        this.clock = clock;
    }

    @Override
    public List<Product> listActiveProducts() {
        List<Product> products = new ArrayList<>();
        for (PlanRow plan : planMapper.selectActiveAll()) {
            products.add(planProduct(plan));
        }
        for (CreditPackRow pack : creditPackMapper.selectActiveAll()) {
            products.add(packProduct(pack));
        }
        return products;
    }

    @Override
    public Product findActivePlan(String code) {
        PlanRow plan = planMapper.selectByCode(code);
        return plan != null && STATUS_ACTIVE.equals(plan.getStatus()) ? planProduct(plan) : null;
    }

    @Override
    public Product findActivePack(String code) {
        CreditPackRow pack = creditPackMapper.selectByCode(code);
        return pack != null && STATUS_ACTIVE.equals(pack.getStatus()) ? packProduct(pack) : null;
    }

    @Override
    public boolean hasActiveSubscription(long userId) {
        return subscriptionMapper.selectActiveByUserId(userId, clock.instant()) != null;
    }

    private static Product planProduct(PlanRow plan) {
        return new Product(
                TYPE_PLAN,
                plan.getCode(),
                plan.getName(),
                plan.getPriceCents(),
                plan.getIncludedMicros(),
                plan.getPeriodDays());
    }

    private static Product packProduct(CreditPackRow pack) {
        return new Product(
                TYPE_PACK, pack.getCode(), pack.getName(), pack.getPriceCents(), pack.getIncludedMicros(), null);
    }
}
