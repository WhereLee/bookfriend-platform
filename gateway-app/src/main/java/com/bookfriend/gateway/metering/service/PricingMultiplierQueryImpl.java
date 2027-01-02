package com.bookfriend.gateway.metering.service;

import com.bookfriend.gateway.port.PricingMultiplierQuery;
import org.springframework.stereotype.Service;

/** Metering-owned adapter for {@link PricingMultiplierQuery}. */
@Service
public class PricingMultiplierQueryImpl implements PricingMultiplierQuery {

    private final PricingService pricingService;

    public PricingMultiplierQueryImpl(PricingService pricingService) {
        this.pricingService = pricingService;
    }

    @Override
    public Double multiplierFor(String model) {
        return pricingService.multiplierFor(model);
    }
}
