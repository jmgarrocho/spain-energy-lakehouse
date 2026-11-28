package dev.spainenergy.insights.application;

import static dev.spainenergy.insights.testing.Fixtures.JAN_15;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_AVERAGE_MW;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_MAE_MW;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_MIN_LOCAL;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_MIN_MW;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_MIN_UTC;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_PEAK_LOCAL;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_PEAK_MW;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_PEAK_UTC;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_WAPE_PERCENT;
import static dev.spainenergy.insights.testing.Fixtures.MARCH_30;
import static dev.spainenergy.insights.testing.Fixtures.OCTOBER_26;
import static dev.spainenergy.insights.testing.Fixtures.completeJan15;
import static dev.spainenergy.insights.testing.Fixtures.completeMarch30;
import static dev.spainenergy.insights.testing.Fixtures.completeOctober26;
import static dev.spainenergy.insights.testing.Fixtures.constant;
import static dev.spainenergy.insights.testing.Fixtures.empty;
import static dev.spainenergy.insights.testing.Fixtures.hourStart;
import static dev.spainenergy.insights.testing.Fixtures.hourly;
import static dev.spainenergy.insights.testing.Fixtures.jan15Forecasted;
import static dev.spainenergy.insights.testing.Fixtures.jan15Real;
import static dev.spainenergy.insights.testing.Fixtures.series;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.domain.Megawatts;
import dev.spainenergy.insights.ports.DemandSeries;
import dev.spainenergy.insights.ports.HourlyDemand;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class DailyFactsTest {

    private static final double EPS = 1e-9;

    // Criterion 1: average, peak and minimum real demand with their local hour, forecast MAE in MW and %.

    @Test
    void computesFactsForCompleteDay() {
        DailyFacts facts = DailyFacts.from(completeJan15());

        assertEquals(JAN_15, facts.day());
        assertEquals(24, facts.hours());
        assertEquals(JAN_15_AVERAGE_MW, facts.averageReal().value(), EPS);
        assertEquals(JAN_15_PEAK_MW, facts.peakReal().demand().value(), EPS);
        assertEquals(JAN_15_PEAK_UTC, facts.peakReal().hourStartUtc());
        assertEquals(JAN_15_PEAK_LOCAL, facts.peakReal().localTime());
        assertEquals(JAN_15_MIN_MW, facts.minimumReal().demand().value(), EPS);
        assertEquals(JAN_15_MIN_UTC, facts.minimumReal().hourStartUtc());
        assertEquals(JAN_15_MIN_LOCAL, facts.minimumReal().localTime());
        assertEquals(JAN_15_MAE_MW, facts.forecastMae().value(), EPS);
        assertEquals(JAN_15_WAPE_PERCENT, facts.forecastWapePercent(), EPS);
    }

    @Test
    void forecastErrorIsAbsoluteSoOverAndUnderForecastsDoNotCancel() {
        // Errors alternate +200 / -200: a signed mean would be 0.
        DailyFacts facts = DailyFacts.from(completeJan15());

        assertTrue(facts.forecastMae().value() > 0);
    }

    @Test
    void perfectForecastHasZeroError() {
        double[] real = jan15Real();
        DailyFacts facts = DailyFacts.from(series(JAN_15, real, real.clone()));

        assertEquals(0, facts.forecastMae().value(), EPS);
        assertEquals(0, facts.forecastWapePercent(), EPS);
    }

    @Test
    void forecastErrorPairsHoursByUtcInstantNotByListPosition() {
        // Same rows, forecasted list in another order: the error must be the same.
        DemandSeries ordered = completeJan15();
        List<HourlyDemand> shuffled = new ArrayList<>(ordered.forecasted());
        Collections.shuffle(shuffled, new Random(42));

        DailyFacts facts = DailyFacts.from(new DemandSeries(JAN_15, ordered.real(), shuffled));

        assertEquals(JAN_15_MAE_MW, facts.forecastMae().value(), EPS);
    }

    @Test
    void factsDoNotDependOnRowOrder() {
        DemandSeries ordered = completeJan15();
        List<HourlyDemand> real = new ArrayList<>(ordered.real());
        List<HourlyDemand> forecasted = new ArrayList<>(ordered.forecasted());
        Collections.reverse(real);
        Collections.shuffle(forecasted, new Random(7));

        assertEquals(DailyFacts.from(ordered), DailyFacts.from(new DemandSeries(JAN_15, real, forecasted)));
    }

    @Test
    void peakTieGoesToEarliestHour() {
        // Assumption: with equal values the earliest UTC hour is reported, so the result is deterministic.
        double[] real = constant(24, 20000);
        real[5] = 25000;
        real[17] = 25000;

        DailyFacts facts = DailyFacts.from(series(JAN_15, real, real.clone()));

        assertEquals(hourStart(JAN_15, 5), facts.peakReal().hourStartUtc());
        assertEquals("05:00 CET", facts.peakReal().localTime());
    }

    @Test
    void localTimeOfAnEveningHourIsTheMadridHourNotTheUtcHour() {
        // 23:00 CET is 22:00Z on the same date: the local hour must not be the UTC one.
        double[] real = constant(24, 20000);
        real[23] = 40000;

        DailyFacts facts = DailyFacts.from(series(JAN_15, real, real.clone()));

        assertEquals(Instant.parse("2025-01-15T22:00:00Z"), facts.peakReal().hourStartUtc());
        assertEquals("23:00 CET", facts.peakReal().localTime());
    }

    // Criterion 3: DST days use the expected hour count; local hours carry the zone abbreviation.

    @Test
    void octoberDstDayHas25HoursAndTellsTheTwo0200HoursApart() {
        DailyFacts facts = DailyFacts.from(completeOctober26());

        assertEquals(OCTOBER_26, facts.day());
        assertEquals(25, facts.hours());
        assertEquals(Instant.parse("2025-10-26T00:00:00Z"), facts.peakReal().hourStartUtc());
        assertEquals("02:00 CEST", facts.peakReal().localTime());
        assertEquals(Instant.parse("2025-10-26T01:00:00Z"), facts.minimumReal().hourStartUtc());
        assertEquals("02:00 CET", facts.minimumReal().localTime());
        assertEquals(20000, facts.averageReal().value(), EPS);
    }

    @Test
    void octoberSecond0200HourAsPeakIsCet() {
        double[] real = constant(25, 20000);
        real[3] = 30000;

        DailyFacts facts = DailyFacts.from(series(OCTOBER_26, real, real.clone()));

        assertEquals("02:00 CET", facts.peakReal().localTime());
    }

    @Test
    void marchDstDayHas23HoursAndSkips0200() {
        DailyFacts facts = DailyFacts.from(completeMarch30());

        assertEquals(MARCH_30, facts.day());
        assertEquals(23, facts.hours());
        assertEquals(Instant.parse("2025-03-30T01:00:00Z"), facts.peakReal().hourStartUtc());
        assertEquals("03:00 CEST", facts.peakReal().localTime());
        assertEquals(Instant.parse("2025-03-30T00:00:00Z"), facts.minimumReal().hourStartUtc());
        assertEquals("01:00 CET", facts.minimumReal().localTime());
        // 21 x 20000 + 30000 + 10000 over 23 hours
        assertEquals(20000, facts.averageReal().value(), EPS);
    }

    @Test
    void averageOnDstDayDividesByTheDaysHourCount() {
        // 25 hours, all 25000 except one hour at 0: mean = 24 * 25000 / 25 = 24000 (not / 24).
        double[] real = constant(25, 25000);
        real[10] = 0;

        DailyFacts facts = DailyFacts.from(series(OCTOBER_26, real, real.clone()));

        assertEquals(24000, facts.averageReal().value(), EPS);
    }

    @Test
    void octoberDayWith24HoursIsIncomplete() {
        double[] values = constant(24, 20000);

        assertIncomplete(series(OCTOBER_26, values, values.clone()), "2025-10-26");
    }

    @Test
    void marchDayWith24HoursIsIncomplete() {
        // The 24th hour starts at the next day's local midnight: outside the day's UTC bounds.
        double[] values = constant(24, 20000);

        assertIncomplete(series(MARCH_30, values, values.clone()), "2025-03-30");
    }

    // Criterion 5: no rows or an incomplete series fails.

    @Test
    void failsWhenGoldHasNoRows() {
        assertIncomplete(empty(JAN_15), "2025-01-15");
    }

    @Test
    void failsWhenRealSeriesHasFewerHoursThanTheDay() {
        double[] real = Arrays.copyOf(jan15Real(), 23);

        IllegalStateException e = assertIncomplete(series(JAN_15, real, jan15Forecasted()), "2025-01-15");

        assertTrue(e.getMessage().contains("23"), e.getMessage());
        assertTrue(e.getMessage().contains("24"), e.getMessage());
    }

    @Test
    void failsWhenRealSeriesIsEmptyButForecastIsComplete() {
        assertIncomplete(new DemandSeries(JAN_15, List.of(), hourly(JAN_15, jan15Forecasted())), "2025-01-15");
    }

    @Test
    void failsWhenForecastedSeriesIsIncomplete() {
        double[] forecasted = Arrays.copyOf(jan15Forecasted(), 20);

        assertIncomplete(series(JAN_15, jan15Real(), forecasted), "2025-01-15");
    }

    @Test
    void failsWhenAnHourIsRepeatedEvenIfTheCountMatches() {
        List<HourlyDemand> real = new ArrayList<>(hourly(JAN_15, jan15Real()));
        real.set(23, new HourlyDemand(real.get(22).hourStartUtc(), Megawatts.of(20000)));

        assertIncomplete(new DemandSeries(JAN_15, real, hourly(JAN_15, jan15Forecasted())), "2025-01-15");
    }

    @Test
    void failsWhenAnHourIsOutsideTheDaysUtcBounds() {
        // 24 rows shifted one hour back: the first one belongs to the previous day.
        List<HourlyDemand> real = new ArrayList<>();
        for (HourlyDemand row : hourly(JAN_15, jan15Real())) {
            real.add(new HourlyDemand(row.hourStartUtc().minusSeconds(3600), row.demand()));
        }

        assertIncomplete(new DemandSeries(JAN_15, real, hourly(JAN_15, jan15Forecasted())), "2025-01-15");
    }

    @Test
    void failsWhenRealHasMoreRowsThanHoursInTheDay() {
        List<HourlyDemand> real = new ArrayList<>(hourly(JAN_15, jan15Real()));
        real.add(new HourlyDemand(JAN_15.endUtc(), Megawatts.of(20000)));

        assertIncomplete(new DemandSeries(JAN_15, real, hourly(JAN_15, jan15Forecasted())), "2025-01-15");
    }

    @Test
    void failsWhenARealHourHasFewerThan12FiveMinuteValues() {
        List<HourlyDemand> real = new ArrayList<>(hourly(JAN_15, jan15Real()));
        HourlyDemand last = real.get(23);
        real.set(23, new HourlyDemand(last.hourStartUtc(), last.demand(), 1));

        IllegalStateException e =
                assertIncomplete(new DemandSeries(JAN_15, real, hourly(JAN_15, jan15Forecasted())), "2025-01-15");

        assertTrue(e.getMessage().contains("1 of 12"), e.getMessage());
    }

    @Test
    void failsWhenAForecastedHourHasFewerThan12FiveMinuteValues() {
        List<HourlyDemand> forecasted = new ArrayList<>(hourly(JAN_15, jan15Forecasted()));
        HourlyDemand first = forecasted.get(0);
        forecasted.set(0, new HourlyDemand(first.hourStartUtc(), first.demand(), 11));

        assertIncomplete(new DemandSeries(JAN_15, hourly(JAN_15, jan15Real()), forecasted), "2025-01-15");
    }

    @Test
    void peakAndMinimumAreThe5MinuteExtremesNotTheHourlyAverages() {
        // Hour 4 has the highest average (21150) but hour 6 holds the highest 5-minute value; hour 9 has the lowest
        // average (18850) but hour 10 holds the lowest 5-minute value.
        List<HourlyDemand> real = new ArrayList<>(hourly(JAN_15, jan15Real()));
        HourlyDemand six = real.get(6);
        real.set(6, new HourlyDemand(six.hourStartUtc(), six.demand(), six.demand(), Megawatts.of(25000), 12));
        HourlyDemand ten = real.get(10);
        real.set(10, new HourlyDemand(ten.hourStartUtc(), ten.demand(), Megawatts.of(15000), ten.demand(), 12));

        DailyFacts facts = DailyFacts.from(new DemandSeries(JAN_15, real, hourly(JAN_15, jan15Forecasted())));

        assertEquals(25000, facts.peakReal().demand().value(), EPS);
        assertEquals(hourStart(JAN_15, 6), facts.peakReal().hourStartUtc());
        assertEquals("06:00 CET", facts.peakReal().localTime());
        assertEquals(15000, facts.minimumReal().demand().value(), EPS);
        assertEquals("10:00 CET", facts.minimumReal().localTime());
        assertEquals(JAN_15_AVERAGE_MW, facts.averageReal().value(), EPS);
        assertEquals(JAN_15_MAE_MW, facts.forecastMae().value(), EPS);
    }

    @Test
    void biasIsTheMeanSignedErrorRealMinusForecasted() {
        assertEquals(0, DailyFacts.from(completeJan15()).forecastBiasMw(), EPS);

        double[] real = jan15Real();
        double[] tooLow = real.clone();
        for (int i = 0; i < tooLow.length; i++) {
            tooLow[i] -= 150;
        }
        DailyFacts facts = DailyFacts.from(series(JAN_15, real, tooLow));

        assertEquals(150, facts.forecastBiasMw(), EPS);
        assertEquals(150, facts.forecastMae().value(), EPS);
        assertEquals(0.75, facts.forecastWapePercent(), EPS);
    }

    @Test
    void forecastTooHighGivesNegativeBias() {
        double[] real = jan15Real();
        double[] tooHigh = real.clone();
        for (int i = 0; i < tooHigh.length; i++) {
            tooHigh[i] += 80;
        }

        assertEquals(-80, DailyFacts.from(series(JAN_15, real, tooHigh)).forecastBiasMw(), EPS);
    }

    @Test
    void zeroAverageRealDemandFailsInsteadOfReportingZeroWape() {
        double[] zeros = new double[24];

        assertThrows(IllegalStateException.class, () -> DailyFacts.from(series(JAN_15, zeros, zeros.clone())));
    }

    private static IllegalStateException assertIncomplete(DemandSeries series, String date) {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> DailyFacts.from(series));
        assertTrue(e.getMessage().contains(date), e.getMessage());
        return e;
    }
}
