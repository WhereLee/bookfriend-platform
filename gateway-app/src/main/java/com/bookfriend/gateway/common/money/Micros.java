package com.bookfriend.gateway.common.money;

/**
 * Non-negative monetary amount in micros: {@code 1 CNY = 1_000_000 micros}.
 *
 * <p>All credit buckets, holds and price snapshots use this unit; payment amounts in RMB fen are
 * kept separately as {@code long} fen and never mixed with micros.
 */
public record Micros(long amount) implements Comparable<Micros> {

    public static final Micros ZERO = new Micros(0);

    public Micros {
        if (amount < 0) {
            throw new IllegalArgumentException("micros amount must be non-negative");
        }
    }

    public static Micros of(long amount) {
        return amount == 0 ? ZERO : new Micros(amount);
    }

    public Micros plus(Micros other) {
        return new Micros(Math.addExact(amount, other.amount));
    }

    public Micros minus(Micros other) {
        return new Micros(Math.subtractExact(amount, other.amount));
    }

    public boolean isZero() {
        return amount == 0;
    }

    public boolean isPositive() {
        return amount > 0;
    }

    public Micros min(Micros other) {
        return amount <= other.amount ? this : other;
    }

    @Override
    public int compareTo(Micros other) {
        return Long.compare(amount, other.amount);
    }
}
