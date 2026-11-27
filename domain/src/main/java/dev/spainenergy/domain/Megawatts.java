package dev.spainenergy.domain;

/**
 * Electric power in megawatts. A value object, so units are never mixed up with plain doubles.
 * Demand and generation cannot be negative; NaN and infinity are rejected.
 */
public record Megawatts(double value) implements Comparable<Megawatts> {

    public Megawatts {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new IllegalArgumentException("Megawatts must be a finite number, got " + value);
        }
        if (value < 0) {
            throw new IllegalArgumentException("Megawatts cannot be negative, got " + value);
        }
    }

    public static Megawatts of(double value) {
        return new Megawatts(value);
    }

    public Megawatts plus(Megawatts other) {
        return new Megawatts(value + other.value);
    }

    @Override
    public int compareTo(Megawatts other) {
        return Double.compare(value, other.value);
    }
}
