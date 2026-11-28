package dev.spainenergy.insights.application;

import dev.spainenergy.domain.Megawatts;
import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.insights.ports.DemandSeries;
import dev.spainenergy.insights.ports.HourlyDemand;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The numbers of a day's summary, computed here and never by the LLM.
 *
 * @param hours hours in the Spanish day: 23, 24 or 25
 * @param averageReal mean of the hourly average {@code real} demand ({@code avg_demand_mw})
 * @param peakReal highest 5-minute {@code real} demand of the day ({@code max_demand_mw}) and the hour it fell in
 *     (earliest hour on a tie)
 * @param minimumReal lowest 5-minute {@code real} demand of the day ({@code min_demand_mw}) and the hour it fell in
 *     (earliest hour on a tie)
 * @param forecastMae mean absolute error of {@code forecasted} against {@code real}, hour by hour, on the hourly
 *     averages
 * @param forecastWapePercent weighted absolute percentage error: {@code Σ|real − forecasted| / Σ real × 100},
 *     which equals {@code forecastMae / averageReal × 100} (not MAPE, which averages per-hour percentages)
 * @param forecastBiasMw mean signed error {@code real − forecasted} (ADR-002) in MW: positive when the forecast was
 *     too low, negative when too high. A plain double because {@link Megawatts} cannot be negative
 */
public record DailyFacts(
        SpanishDay day,
        int hours,
        Megawatts averageReal,
        Extreme peakReal,
        Extreme minimumReal,
        Megawatts forecastMae,
        double forecastWapePercent,
        double forecastBiasMw) {

    /** Local time with the zone abbreviation, e.g. {@code 02:00 CEST} and {@code 02:00 CET} on the October day. */
    private static final DateTimeFormatter LOCAL_TIME =
            DateTimeFormatter.ofPattern("HH:mm zzz", Locale.ENGLISH).withZone(SpanishDay.ZONE);

    /** An extreme value of the day and the hour it fell in: UTC start, Europe/Madrid time for presentation. */
    public record Extreme(Instant hourStartUtc, String localTime, Megawatts demand) {}

    /**
     * Computes the facts of a complete day.
     *
     * @throws IllegalStateException if either series does not have exactly one row per hour of the day, each
     *     built from all 12 five-minute values
     */
    public static DailyFacts from(DemandSeries series) {
        SpanishDay day = series.day();
        Map<Instant, HourlyDemand> real = completeHours(day, "real", series.real());
        Map<Instant, HourlyDemand> forecasted = completeHours(day, "forecasted", series.forecasted());

        // Iterating in UTC order makes the sums (and so the facts) independent of the row order.
        double realSum = 0;
        double errorSum = 0;
        double signedErrorSum = 0;
        for (HourlyDemand hour : real.values()) {
            realSum += hour.demand().value();
            double error = hour.demand().value()
                    - forecasted.get(hour.hourStartUtc()).demand().value();
            errorSum += Math.abs(error);
            signedErrorSum += error;
        }
        int hours = real.size();
        double average = realSum / hours;
        double mae = errorSum / hours;
        if (average == 0) {
            throw new IllegalStateException("Gold day " + day + " has zero average real demand; WAPE is undefined");
        }

        // Strict comparisons in UTC order: on a tie the earliest hour wins.
        HourlyDemand peak = null;
        HourlyDemand minimum = null;
        for (HourlyDemand hour : real.values()) {
            if (peak == null || hour.maxDemand().compareTo(peak.maxDemand()) > 0) {
                peak = hour;
            }
            if (minimum == null || hour.minDemand().compareTo(minimum.minDemand()) < 0) {
                minimum = hour;
            }
        }
        return new DailyFacts(
                day,
                hours,
                Megawatts.of(average),
                extreme(peak.hourStartUtc(), peak.maxDemand()),
                extreme(minimum.hourStartUtc(), minimum.minDemand()),
                Megawatts.of(mae),
                mae / average * 100,
                signedErrorSum / hours);
    }

    private static Map<Instant, HourlyDemand> completeHours(SpanishDay day, String name, List<HourlyDemand> rows) {
        int expected = day.hours();
        Set<Instant> grid = new HashSet<>();
        for (int i = 0; i < expected; i++) {
            grid.add(day.startUtc().plus(Duration.ofHours(i)));
        }
        Set<Instant> seen = new HashSet<>();
        for (HourlyDemand row : rows) {
            Instant hour = row.hourStartUtc();
            if (!grid.contains(hour)) {
                throw incomplete(day, name, rows.size(), expected, "hour " + hour + " is not an hour of the day");
            }
            if (!seen.add(hour)) {
                throw incomplete(day, name, rows.size(), expected, "hour " + hour + " is repeated");
            }
            if (row.intervalCount() != HourlyDemand.COMPLETE_INTERVALS) {
                throw incomplete(
                        day,
                        name,
                        rows.size(),
                        expected,
                        "hour " + hour + " has " + row.intervalCount() + " of " + HourlyDemand.COMPLETE_INTERVALS
                                + " five-minute values");
            }
        }
        if (rows.size() != expected) {
            throw incomplete(day, name, rows.size(), expected, "missing hours");
        }
        return rows.stream()
                .collect(Collectors.toMap(HourlyDemand::hourStartUtc, row -> row, (a, b) -> a, TreeMap::new));
    }

    private static IllegalStateException incomplete(
            SpanishDay day, String name, int rows, int expected, String reason) {
        return new IllegalStateException("Gold day " + day + " is incomplete: series '" + name + "' has " + rows
                + " rows, expected " + expected + " (" + reason + ")");
    }

    private static Extreme extreme(Instant hourStartUtc, Megawatts demand) {
        return new Extreme(hourStartUtc, LOCAL_TIME.format(hourStartUtc), demand);
    }
}
