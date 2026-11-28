package dev.spainenergy.insights.ports;

import dev.spainenergy.domain.Megawatts;
import java.time.Instant;
import java.util.Objects;

/**
 * One UTC hour of a gold series ({@code gold.fact_demand_hourly}): the mean, lowest and highest of its 5-minute
 * values ({@code avg_/min_/max_demand_mw}) and how many values it was built from ({@code interval_count}, 12 when
 * the hour is complete).
 */
public record HourlyDemand(
        Instant hourStartUtc, Megawatts demand, Megawatts minDemand, Megawatts maxDemand, int intervalCount) {

    /** 5-minute values in a complete hour. */
    public static final int COMPLETE_INTERVALS = 12;

    public HourlyDemand {
        Objects.requireNonNull(hourStartUtc, "hourStartUtc");
        Objects.requireNonNull(demand, "demand");
        Objects.requireNonNull(minDemand, "minDemand");
        Objects.requireNonNull(maxDemand, "maxDemand");
    }

    /** An hour whose 5-minute values were all equal to {@code demand}, built from {@code intervalCount} values. */
    public HourlyDemand(Instant hourStartUtc, Megawatts demand, int intervalCount) {
        this(hourStartUtc, demand, demand, demand, intervalCount);
    }

    /** A complete hour (12 five-minute values) whose values were all equal to {@code demand}. */
    public HourlyDemand(Instant hourStartUtc, Megawatts demand) {
        this(hourStartUtc, demand, COMPLETE_INTERVALS);
    }
}
