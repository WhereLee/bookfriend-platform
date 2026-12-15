package com.bookfriend.foundation.quota.service;

import com.bookfriend.foundation.quota.domain.PricingRuleAdmin;
import com.bookfriend.foundation.quota.persistence.PricingMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PricingAdminService {

    private final PricingMapper pricing;
    private final PricingCache cache;
    private final Clock clock;

    public PricingAdminService(PricingMapper pricing, PricingCache cache, Clock clock) {
        this.pricing = pricing;
        this.cache = cache;
        this.clock = clock;
    }

    public List<PricingRuleAdmin> list() {
        return pricing.listAll();
    }

    @Transactional
    public PricingRuleAdmin create(String provider, String model, long inputCreditsPerK,
                                   long outputCreditsPerK, long reasoningCreditsPerK,
                                   long cachedCreditsPerK, LocalDateTime effectiveFrom,
                                   Boolean active) {
        String normalizedProvider = provider == null ? "" : provider.trim();
        String normalizedModel = model == null ? "" : model.trim();
        if (normalizedProvider.isEmpty() || normalizedProvider.length() > 64
                || normalizedModel.isEmpty() || normalizedModel.length() > 64) {
            throw new QuotaExceptions.QuotaValidationException("provider/model 不合法");
        }
        if (inputCreditsPerK < 0 || outputCreditsPerK < 0 || reasoningCreditsPerK < 0
                || cachedCreditsPerK < 0) {
            throw new QuotaExceptions.QuotaValidationException("定价费率不能为负");
        }
        if (effectiveFrom == null) {
            throw new QuotaExceptions.QuotaValidationException("生效时间不能为空");
        }
        boolean enabled = active == null || active;
        pricing.insertAdmin(normalizedProvider, normalizedModel, inputCreditsPerK,
                outputCreditsPerK, reasoningCreditsPerK, cachedCreditsPerK, effectiveFrom,
                enabled, LocalDateTime.now(clock));
        PricingRuleAdmin created = pricing.findAdminById(pricing.lastInsertId());
        afterCommit(() -> cache.evict(normalizedProvider, normalizedModel));
        return created;
    }

    @Transactional
    public PricingRuleAdmin deactivate(long id) {
        PricingRuleAdmin existing = pricing.findAdminById(id);
        if (existing == null) {
            throw new QuotaExceptions.PricingRuleNotFoundException();
        }
        pricing.deactivate(id);
        afterCommit(() -> cache.evict(existing.provider(), existing.model()));
        return pricing.findAdminById(id);
    }

    private static void afterCommit(Runnable action) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager
                    .registerSynchronization(
                            new org.springframework.transaction.support.TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    action.run();
                                }
                            });
        } else {
            action.run();
        }
    }
}
