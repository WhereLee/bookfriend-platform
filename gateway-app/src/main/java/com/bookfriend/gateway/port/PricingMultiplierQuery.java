package com.bookfriend.gateway.port;

/** Read-only pricing multiplier lookup (metering implements). */
public interface PricingMultiplierQuery {

    /** Relative cost multiplier of a model, or {@code null} when no effective price exists. */
    Double multiplierFor(String model);
}
