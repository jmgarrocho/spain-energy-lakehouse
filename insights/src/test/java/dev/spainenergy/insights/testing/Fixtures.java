package dev.spainenergy.insights.testing;

import dev.spainenergy.domain.Megawatts;
import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.insights.ports.DemandSeries;
import dev.spainenergy.insights.ports.HourlyDemand;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * Inline gold fixtures. Hour {@code i} of a day starts at {@code day.startUtc() + i hours}, so DST days are built from
 * the day's real UTC bounds, never from local hours.
 */
public final class Fixtures {

    public static final SpanishDay JAN_15 = SpanishDay.parse("2025-01-15");
    public static final SpanishDay MARCH_30 = SpanishDay.parse("2025-03-30");
    public static final SpanishDay OCTOBER_26 = SpanishDay.parse("2025-10-26");

    public static final String KEY_JAN_15 = "insights/daily_summary/local_date=2025-01-15/summary.json";

    /** 2025-01-16T00:30+01:00 in Madrid, still 2025-01-15 in UTC. Clock zone is UTC on purpose. */
    public static final Clock JUST_AFTER_MADRID_MIDNIGHT_JAN_16 =
            Clock.fixed(Instant.parse("2025-01-15T23:30:00Z"), ZoneOffset.UTC);

    /** Clock far after every fixture day, for tests that pass explicit DST dates. */
    public static final Clock LATE_2025 = Clock.fixed(Instant.parse("2025-12-01T12:00:00Z"), ZoneOffset.UTC);

    /*
     * Complete 2025-01-15 (24 hours, CET = UTC+1). real(i) = 18850 + 100 * ((5i + 3) mod 24), a permutation of
     * 18850, 18950, ..., 21150, so:
     *   average real = 20000 MW
     *   peak    = 21150 MW at i = 4  -> 04:00 CET, 2025-01-15T03:00:00Z
     *   minimum = 18850 MW at i = 9  -> 09:00 CET, 2025-01-15T08:00:00Z
     * forecasted(i) = real(i) + 200 (even i) or - 200 (odd i): MAE = 200 MW = 1.0 % of the average real.
     */
    public static final double JAN_15_AVERAGE_MW = 20000;
    public static final double JAN_15_PEAK_MW = 21150;
    public static final Instant JAN_15_PEAK_UTC = Instant.parse("2025-01-15T03:00:00Z");
    public static final String JAN_15_PEAK_LOCAL = "04:00 CET";
    public static final double JAN_15_MIN_MW = 18850;
    public static final Instant JAN_15_MIN_UTC = Instant.parse("2025-01-15T08:00:00Z");
    public static final String JAN_15_MIN_LOCAL = "09:00 CET";
    public static final double JAN_15_MAE_MW = 200;
    public static final double JAN_15_WAPE_PERCENT = 1.0;
    /** Over- and under-forecasts of 200 MW alternate, so the signed bias is 0. */
    public static final double JAN_15_BIAS_MW = 0;

    public static double[] jan15Real() {
        double[] values = new double[24];
        for (int i = 0; i < 24; i++) {
            values[i] = 18850 + 100 * ((5 * i + 3) % 24);
        }
        return values;
    }

    public static double[] jan15Forecasted() {
        double[] real = jan15Real();
        double[] values = new double[24];
        for (int i = 0; i < 24; i++) {
            values[i] = real[i] + (i % 2 == 0 ? 200 : -200);
        }
        return values;
    }

    public static DemandSeries completeJan15() {
        return series(JAN_15, jan15Real(), jan15Forecasted());
    }

    /*
     * 2025-10-26: 25 hours. UTC 2025-10-25T22:00Z is 00:00 CEST; i = 2 (2025-10-26T00:00Z) is 02:00 CEST and
     * i = 3 (2025-10-26T01:00Z) is 02:00 CET. Peak at the first 02:00, minimum at the second; all others 20000.
     */
    public static DemandSeries completeOctober26() {
        double[] real = constant(25, 20000);
        real[2] = 30000;
        real[3] = 10000;
        return series(OCTOBER_26, real, real.clone());
    }

    /*
     * 2025-03-30: 23 hours. i = 0 (2025-03-29T23:00Z) is 00:00 CET, i = 1 is 01:00 CET, i = 2 (2025-03-30T01:00Z)
     * is 03:00 CEST. Peak at 03:00 CEST, minimum at 01:00 CET; all others 20000.
     */
    public static DemandSeries completeMarch30() {
        double[] real = constant(23, 20000);
        real[2] = 30000;
        real[1] = 10000;
        return series(MARCH_30, real, real.clone());
    }

    public static double[] constant(int hours, double value) {
        double[] values = new double[hours];
        java.util.Arrays.fill(values, value);
        return values;
    }

    /** One row per value: value {@code i} is the hour starting at {@code day.startUtc() + i hours}. */
    public static List<HourlyDemand> hourly(SpanishDay day, double... values) {
        List<HourlyDemand> rows = new ArrayList<>();
        for (int i = 0; i < values.length; i++) {
            rows.add(new HourlyDemand(hourStart(day, i), Megawatts.of(values[i])));
        }
        return rows;
    }

    public static Instant hourStart(SpanishDay day, int index) {
        return day.startUtc().plus(Duration.ofHours(index));
    }

    public static DemandSeries series(SpanishDay day, double[] real, double[] forecasted) {
        return new DemandSeries(day, hourly(day, real), hourly(day, forecasted));
    }

    public static DemandSeries empty(SpanishDay day) {
        return new DemandSeries(day, List.of(), List.of());
    }

    private Fixtures() {}
}
