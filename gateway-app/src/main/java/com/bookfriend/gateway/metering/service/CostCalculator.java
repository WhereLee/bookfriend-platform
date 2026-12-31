package com.bookfriend.gateway.metering.service;

import com.bookfriend.gateway.common.money.Micros;
import java.math.BigInteger;

/**
 * Deterministic cost formula: {@code ceil((prompt * inputUnit + completion * outputUnit) / 1_000_000)}
 * where unit prices are micros per million tokens. Uses {@link BigInteger} to avoid overflow.
 */
public final class CostCalculator {

    public static final long TOKENS_PER_PRICE_UNIT = 1_000_000L;
    private static final BigInteger MILLION = BigInteger.valueOf(TOKENS_PER_PRICE_UNIT);

    private CostCalculator() {}

    public static Micros cost(long promptTokens, long completionTokens, long inputUnitPrice, long outputUnitPrice) {
        if (promptTokens < 0 || completionTokens < 0 || inputUnitPrice < 0 || outputUnitPrice < 0) {
            throw new IllegalArgumentException("tokens and prices must be non-negative");
        }
        BigInteger numerator = BigInteger.valueOf(promptTokens)
                .multiply(BigInteger.valueOf(inputUnitPrice))
                .add(BigInteger.valueOf(completionTokens).multiply(BigInteger.valueOf(outputUnitPrice)));
        if (numerator.signum() == 0) {
            return Micros.ZERO;
        }
        BigInteger[] division = numerator.divideAndRemainder(MILLION);
        BigInteger result = division[1].signum() == 0 ? division[0] : division[0].add(BigInteger.ONE);
        return Micros.of(result.longValueExact());
    }
}
