package dev.spainenergy.insights.adapters.out.athena;

import static dev.spainenergy.insights.adapters.out.athena.FakeAthenaClient.row;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15;
import static dev.spainenergy.insights.testing.Fixtures.OCTOBER_26;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.domain.Megawatts;
import dev.spainenergy.insights.ports.DemandSeries;
import dev.spainenergy.insights.ports.HourlyDemand;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.athena.model.QueryExecutionState;
import software.amazon.awssdk.services.athena.model.StartQueryExecutionRequest;

/**
 * Assumed result contract of the gold query: columns {@code hour_start_utc} (ISO-8601 UTC string, e.g. from
 * {@code to_iso8601}), {@code series_code} ({@code real} / {@code forecasted}) and {@code avg_demand_mw}, with
 * the header in the first row of the first page.
 */
class AthenaGoldReaderTest {

    private static final String WORKGROUP = "insights-wg";
    private static final String OUTPUT = "s3://test-lake-bucket/athena-results/";
    private static final int MAX_POLLS = 5;

    private final FakeAthenaClient athena = new FakeAthenaClient();
    private final AthenaGoldReader reader = new AthenaGoldReader(athena, WORKGROUP, OUTPUT, Duration.ZERO, MAX_POLLS);

    // Criterion 1: reads real and forecasted hourly demand of the day from gold.

    @Test
    void queriesGoldFactForTheDayPartition() {
        reader.read(JAN_15);

        StartQueryExecutionRequest start = athena.starts().get(0);
        String sql = start.queryString();
        assertTrue(sql.contains("fact_demand_hourly"), sql);
        assertTrue(sql.contains("20250115"), "must filter on the date_key partition: " + sql);
        assertTrue(sql.contains("'real'"), sql);
        assertTrue(sql.contains("'forecasted'"), sql);
        assertEquals(WORKGROUP, start.workGroup());
        assertEquals(OUTPUT, start.resultConfiguration().outputLocation());
    }

    @Test
    void omitsOutputLocationWhenNotConfigured() {
        new AthenaGoldReader(athena, WORKGROUP, null, Duration.ZERO, MAX_POLLS).read(JAN_15);

        StartQueryExecutionRequest start = athena.starts().get(0);
        assertTrue(
                start.resultConfiguration() == null
                        || start.resultConfiguration().outputLocation() == null,
                "the workgroup's own output location must be used");
    }

    @Test
    void parsesRowsIntoRealAndForecastedSeriesSkippingTheHeader() {
        athena.withPages(List.of(
                row("2025-01-14T23:00:00.000Z", "real", "21000.5", "21000.5", "21000.5", "12"),
                row("2025-01-14T23:00:00.000Z", "forecasted", "21100.0", "21100.0", "21100.0", "12"),
                row("2025-01-15T00:00:00.000Z", "real", "20500.0", "20500.0", "20500.0", "12"),
                row("2025-01-15T00:00:00.000Z", "forecasted", "20400.25", "20400.25", "20400.25", "12")));

        DemandSeries series = reader.read(JAN_15);

        assertEquals(JAN_15, series.day());
        assertEquals(
                List.of(
                        new HourlyDemand(Instant.parse("2025-01-14T23:00:00Z"), Megawatts.of(21000.5)),
                        new HourlyDemand(Instant.parse("2025-01-15T00:00:00Z"), Megawatts.of(20500.0))),
                series.real());
        assertEquals(
                List.of(
                        new HourlyDemand(Instant.parse("2025-01-14T23:00:00Z"), Megawatts.of(21100.0)),
                        new HourlyDemand(Instant.parse("2025-01-15T00:00:00Z"), Megawatts.of(20400.25))),
                series.forecasted());
    }

    @Test
    void readsTheIntervalCountOfEachHour() {
        athena.withPages(List.of(row("2025-01-14T23:00:00.000Z", "real", "21000.5", "21000.5", "21000.5", "7")));

        DemandSeries series = reader.read(JAN_15);

        assertEquals(7, series.real().get(0).intervalCount());
        assertTrue(athena.starts().get(0).queryString().contains("interval_count"));
    }

    @Test
    void readsTheMinimumAndMaximumOfEachHour() {
        athena.withPages(List.of(row("2025-01-14T23:00:00.000Z", "real", "21000.5", "20100.0", "21900.0", "12")));

        HourlyDemand hour = reader.read(JAN_15).real().get(0);

        assertEquals(Megawatts.of(21000.5), hour.demand());
        assertEquals(Megawatts.of(20100.0), hour.minDemand());
        assertEquals(Megawatts.of(21900.0), hour.maxDemand());
        String sql = athena.starts().get(0).queryString();
        assertTrue(sql.contains("min_demand_mw") && sql.contains("max_demand_mw"), sql);
    }

    @Test
    void readsEveryResultPage() {
        athena.withPages(
                List.of(row("2025-01-14T23:00:00.000Z", "real", "1.0", "1.0", "1.0", "12")),
                List.of(row("2025-01-15T00:00:00.000Z", "real", "2.0", "2.0", "2.0", "12")),
                List.of(row("2025-01-15T01:00:00.000Z", "real", "3.0", "3.0", "3.0", "12")));

        DemandSeries series = reader.read(JAN_15);

        assertEquals(3, series.real().size());
        assertEquals(3, athena.resultRequests().size());
        assertNull(athena.resultRequests().get(0).nextToken());
    }

    @Test
    void waitsUntilTheQuerySucceeds() {
        athena.withStates(QueryExecutionState.QUEUED, QueryExecutionState.RUNNING, QueryExecutionState.SUCCEEDED)
                .withPages(List.of(row("2025-01-14T23:00:00.000Z", "real", "1.0", "1.0", "1.0", "12")));

        DemandSeries series = reader.read(JAN_15);

        assertEquals(1, series.real().size());
    }

    // Decided in #12 (point 9, option a): polling is bounded; a stuck query is stopped and the read fails.

    @Test
    void queryStillRunningAfterMaxPollsIsStoppedAndFailsWithItsId() {
        athena.withStates(QueryExecutionState.RUNNING);

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> reader.read(JAN_15));

        assertTrue(e.getMessage().contains(FakeAthenaClient.QUERY_ID), e.getMessage());
        assertTrue(e.getMessage().contains("RUNNING"), e.getMessage());
        assertEquals(MAX_POLLS, athena.statusChecks());
        assertEquals(1, athena.stops().size());
        assertEquals(FakeAthenaClient.QUERY_ID, athena.stops().get(0).queryExecutionId());
        assertTrue(athena.resultRequests().isEmpty());
    }

    @Test
    void succeedingOnTheLastAllowedPollIsNotStopped() {
        athena.withStates(
                        QueryExecutionState.QUEUED,
                        QueryExecutionState.RUNNING,
                        QueryExecutionState.RUNNING,
                        QueryExecutionState.RUNNING,
                        QueryExecutionState.SUCCEEDED)
                .withPages(List.of(row("2025-01-14T23:00:00.000Z", "real", "1.0", "1.0", "1.0", "12")));

        DemandSeries series = reader.read(JAN_15);

        assertEquals(1, series.real().size());
        assertEquals(MAX_POLLS, athena.statusChecks());
        assertTrue(athena.stops().isEmpty());
    }

    @Test
    void maxPollsBelowOneIsRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new AthenaGoldReader(athena, WORKGROUP, OUTPUT, Duration.ZERO, 0));
    }

    // Decided in #12 (point 11, option a): a bad cell fails with its row, series, hour and column.

    @Test
    void nullCellFailsWithRowSeriesHourAndColumn() {
        athena.withPages(List.of(
                row("2025-01-14T23:00:00.000Z", "real", "1.0", "1.0", "1.0", "12"),
                row("2025-01-15T00:00:00.000Z", "forecasted", null, "1.0", "1.0", "12")));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> reader.read(JAN_15));

        assertEquals(
                "Gold row 2 (series=forecasted, hour=2025-01-15T00:00:00.000Z) from Athena: avg_demand_mw is NULL"
                        + " or missing",
                e.getMessage());
    }

    @Test
    void missingTrailingCellFailsWithItsColumn() {
        athena.withPages(List.of(row("2025-01-14T23:00:00.000Z", "real", "1.0", "1.0", "1.0")));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> reader.read(JAN_15));

        assertTrue(e.getMessage().contains("interval_count is NULL or missing"), e.getMessage());
    }

    @Test
    void unreadableValuesFailWithTheValueAndColumn() {
        athena.withPages(List.of(row("2025-01-14T23:00:00.000Z", "real", "abc", "1.0", "1.0", "12")));
        IllegalStateException number = assertThrows(IllegalStateException.class, () -> reader.read(JAN_15));
        assertTrue(number.getMessage().contains("avg_demand_mw is not a valid megawatt value: 'abc'"));

        athena.withPages(List.of(row("2025-01-14 23:00:00.000", "real", "1.0", "1.0", "1.0", "12")));
        IllegalStateException time = assertThrows(IllegalStateException.class, () -> reader.read(JAN_15));
        assertTrue(time.getMessage().contains("hour_start_utc is not an ISO-8601 timestamp"), time.getMessage());

        athena.withPages(List.of(row("2025-01-14T23:00:00.000Z", "real", "1.0", "1.0", "1.0", "twelve")));
        IllegalStateException count = assertThrows(IllegalStateException.class, () -> reader.read(JAN_15));
        assertTrue(count.getMessage().contains("interval_count is not an integer: 'twelve'"));
    }

    // Criterion 3: both October 02:00 hours come back as distinct UTC instants.

    @Test
    void keepsBothOctober0200HoursAsDistinctUtcInstants() {
        athena.withPages(List.of(
                row("2025-10-26T00:00:00.000Z", "real", "30000.0", "30000.0", "30000.0", "12"),
                row("2025-10-26T01:00:00.000Z", "real", "10000.0", "10000.0", "10000.0", "12")));

        DemandSeries series = reader.read(OCTOBER_26);

        assertEquals(Instant.parse("2025-10-26T00:00:00Z"), series.real().get(0).hourStartUtc());
        assertEquals(Instant.parse("2025-10-26T01:00:00Z"), series.real().get(1).hourStartUtc());
        assertTrue(athena.starts().get(0).queryString().contains("20251026"));
    }

    // Criterion 5: no rows -> empty series (the use case fails); a failed query fails the call.

    @Test
    void noRowsGivesEmptySeries() {
        athena.withPages();

        DemandSeries series = reader.read(JAN_15);

        assertTrue(series.real().isEmpty());
        assertTrue(series.forecasted().isEmpty());
    }

    @Test
    void failedQueryFailsWithAthenaReasonAndReadsNoResults() {
        athena.failingWith(QueryExecutionState.FAILED, "TABLE_NOT_FOUND: gold.fact_demand_hourly");

        RuntimeException e = assertThrows(RuntimeException.class, () -> reader.read(JAN_15));

        assertTrue(e.getMessage().contains("TABLE_NOT_FOUND"), e.getMessage());
        assertTrue(athena.resultRequests().isEmpty());
    }

    @Test
    void cancelledQueryFails() {
        athena.failingWith(QueryExecutionState.CANCELLED, "cancelled by user");

        assertThrows(RuntimeException.class, () -> reader.read(JAN_15));
        assertTrue(athena.resultRequests().isEmpty());
    }
}
