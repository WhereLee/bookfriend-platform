package com.bookfriend.gateway.metering.service;

import com.bookfriend.gateway.common.api.ApiException;
import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.config.MetadataCache;
import com.bookfriend.gateway.metering.mapper.PricingRuleMapper;
import com.bookfriend.gateway.metering.model.PriceSnapshot;
import com.bookfriend.gateway.metering.model.PricingRuleRow;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Resolves the effective price version for a model at admission time; rules are append-only. */
@Service
public class PricingService {

    private static final String CACHE_PREFIX = "pricing:";
    private static final String BASELINE_KEY = CACHE_PREFIX + "baseline";

    /** Evicts the cached effective price for a model (and the derived multiplier baseline). */
    public void evict(String model) {
        metadataCache.invalidate(CACHE_PREFIX + model);
        metadataCache.invalidate(BASELINE_KEY);
    }

    private final PricingRuleMapper pricingRuleMapper;
    private final MetadataCache metadataCache;
    private final Clock clock;

    public PricingService(PricingRuleMapper pricingRuleMapper, MetadataCache metadataCache, Clock clock) {
        this.pricingRuleMapper = pricingRuleMapper;
        this.metadataCache = metadataCache;
        this.clock = clock;
    }

    /**
     * Relative cost multiplier of a model versus the cheapest currently effective input price
     * (the baseline model is 1.00), rounded to two decimals; {@code null} when the model has no
     * effective price version.
     */
    public Double multiplierFor(String model) {
        PriceSnapshot snapshot;
        try {
            snapshot = resolveEffective(model);
        } catch (ApiException e) {
            return null;
        }
        Long baseline = metadataCache.getOrLoad(BASELINE_KEY, () -> {
            Instant now = clock.instant();
            Map<String, Long> latestPerModel = new HashMap<>();
            for (PricingRuleRow rule : pricingRuleMapper.selectAll(null)) {
                if (rule.getEffectiveFrom().isAfter(now) || rule.getInputPriceMicrosPerMillion() <= 0) {
                    continue;
                }
                latestPerModel.putIfAbsent(rule.getModel(), rule.getInputPriceMicrosPerMillion());
            }
            return latestPerModel.values().stream()
                    .mapToLong(Long::longValue)
                    .min()
                    .orElse(0L);
        });
        if (baseline == null || baseline <= 0) {
            return null;
        }
        return Math.round(snapshot.inputUnitPrice() * 100.0 / baseline) / 100.0;
    }

    /** Returns the price snapshot effective at {@code now}, or throws 503 PRICING_UNAVAILABLE. */
    public PriceSnapshot resolveEffective(String model) {
        PriceSnapshot cachedOrLoaded = metadataCache.getOrLoad(CACHE_PREFIX + model, () -> {
            PricingRuleRow rule = pricingRuleMapper.selectEffective(model, clock.instant());
            return rule == null
                    ? null
                    : new PriceSnapshot(
                            rule.getId(), rule.getInputPriceMicrosPerMillion(), rule.getOutputPriceMicrosPerMillion());
        });
        if (cachedOrLoaded == null) {
            throw new ApiException(ErrorCode.PRICING_UNAVAILABLE);
        }
        return cachedOrLoaded;
    }
}
