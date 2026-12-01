package dev.spainenergy.insights.adapters.out.trino;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.domain.Megawatts;
import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.insights.adapters.out.GoldQuery;
import dev.spainenergy.insights.adapters.out.athena.AthenaGoldReader;
import dev.spainenergy.insights.adapters.out.athena.FakeAthenaClient;
import dev.spainenergy.insights.ports.DemandSeries;
import dev.spainenergy.insights.ports.GoldDemandReader;
import dev.spainenergy.insights.ports.HourlyDemand;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.athena.model.Row;

/**
 * Story #42, criterion 3: {@code TrinoGoldReader} reads gold over JDBC with the same SQL as {@code AthenaGoldReader}
 * ({@code GoldQuery.sql(day)}). Result contract by column index: 1 {@code hour_start_utc} (ISO-8601 with offset),
 * 2 {@code series_code}, 3-5 {@code avg_/min_/max_demand_mw}, 6 {@code interval_count}, all read with
 * {@code getString}. JDBC is a hand-written {@link FakeJdbc}; no Trino, no network.
 */
class TrinoGoldReaderTest {

    private static final SpanishDay JAN_15_2026 = SpanishDay.parse("2026-01-15");
    /** 25 hours: 2026-10-24T22:00Z (00:00 CEST) to 2026-10-25T23:00Z; 02:00 local happens twice. */
    private static final SpanishDay OCTOBER_25_2026 = SpanishDay.parse("2026-10-25");
    /** 23 hours: 02:00 local is skipped. */
    private static final SpanishDay MARCH_29_2026 = SpanishDay.parse("2026-03-29");

    /** The format Trino's {@code to_iso8601} gives for a UTC {@code timestamp with time zone}. */
    private static final DateTimeFormatter TRINO_ISO =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSXXX").withZone(ZoneOffset.UTC);

    private final FakeJdbc jdbc = new FakeJdbc();
    private final TrinoGoldReader reader = new TrinoGoldReader(jdbc::connection);

    // ---------------------------------------------------------------- helpers

    private static String iso(Instant instant) {
        return TRINO_ISO.format(instant);
    }

    private static Instant hour(SpanishDay day, int index) {
        return day.startUtc().plus(Duration.ofHours(index));
    }

    /** A full day: every hour of both series, avg = 20000 + 10 i (+5 for forecasted), min/max = avg -/+ 300. */
    private static DemandSeries fullDay(SpanishDay day) {
        List<HourlyDemand> real = new ArrayList<>();
        List<HourlyDemand> forecasted = new ArrayList<>();
        for (int i = 0; i < day.hours(); i++) {
            real.add(hourly(hour(day, i), 20000 + 10 * i, 12));
            forecasted.add(hourly(hour(day, i), 20005 + 10 * i, 12));
        }
        return new DemandSeries(day, real, forecasted);
    }

    private static HourlyDemand hourly(Instant start, double avg, int intervals) {
        return new HourlyDemand(start, Megawatts.of(avg), Megawatts.of(avg - 300), Megawatts.of(avg + 300), intervals);
    }

    private static String[] cells(HourlyDemand h, String series) {
        return new String[] {
            iso(h.hourStartUtc()),
            series,
            String.valueOf(h.demand().value()),
            String.valueOf(h.minDemand().value()),
            String.valueOf(h.maxDemand().value()),
            String.valueOf(h.intervalCount())
        };
    }

    /** Real rows then forecasted rows, as strings. */
    private static List<String[]> rowsOf(DemandSeries series) {
        List<String[]> rows = new ArrayList<>();
        series.real().forEach(h -> rows.add(cells(h, "real")));
        series.forecasted().forEach(h -> rows.add(cells(h, "forecasted")));
        return rows;
    }

    private void assertEverythingClosed() {
        assertTrue(jdbc.connectionClosed(), "connection must be closed");
        assertTrue(jdbc.statementClosed(), "statement must be closed");
        if (jdbc.resultSetCreated()) {
            assertTrue(jdbc.resultSetClosed(), "result set must be closed");
        }
    }

    // ---------------------------------------------------------------- criterion 3: same SQL, same DemandSeries

    @Test
    void isAGoldDemandReader() {
        assertInstanceOf(GoldDemandReader.class, reader);
    }

    @Test
    void runsTheSharedGoldQueryForTheDayOverJdbc() {
        reader.read(JAN_15_2026);

        assertEquals(List.of(GoldQuery.sql(JAN_15_2026)), jdbc.executedSql());
        assertEquals(1, jdbc.connectionsOpened(), "one connection per read");
    }

    @Test
    void runsTheSameSqlAsAthenaGoldReader() {
        FakeAthenaClient athena = new FakeAthenaClient();
        new AthenaGoldReader(athena, "primary", null, Duration.ZERO, 5).read(OCTOBER_25_2026);

        reader.read(OCTOBER_25_2026);

        assertEquals(athena.starts().get(0).queryString(), jdbc.executedSql().get(0));
    }

    @Test
    void parsesRowsIntoRealAndForecastedSeries() {
        jdbc.withRow("2026-01-14T23:00:00.000Z", "real", "21000.5", "20100.0", "21900.0", "12")
                .withRow("2026-01-14T23:00:00.000Z", "forecasted", "21100.0", "21000.0", "21200.0", "12")
                .withRow("2026-01-15T00:00:00.000Z", "real", "20500.0", "20400.0", "20600.0", "11")
                .withRow("2026-01-15T00:00:00.000Z", "forecasted", "20400.25", "20400.25", "20400.25", "12");

        DemandSeries series = reader.read(JAN_15_2026);

        assertEquals(JAN_15_2026, series.day());
        assertEquals(
                List.of(
                        new HourlyDemand(
                                Instant.parse("2026-01-14T23:00:00Z"),
                                Megawatts.of(21000.5),
                                Megawatts.of(20100.0),
                                Megawatts.of(21900.0),
                                12),
                        new HourlyDemand(
                                Instant.parse("2026-01-15T00:00:00Z"),
                                Megawatts.of(20500.0),
                                Megawatts.of(20400.0),
                                Megawatts.of(20600.0),
                                11)),
                series.real());
        assertEquals(
                List.of(
                        new HourlyDemand(
                                Instant.parse("2026-01-14T23:00:00Z"),
                                Megawatts.of(21100.0),
                                Megawatts.of(21000.0),
                                Megawatts.of(21200.0),
                                12),
                        new HourlyDemand(Instant.parse("2026-01-15T00:00:00Z"), Megawatts.of(20400.25))),
                series.forecasted());
    }

    @Test
    void returnsTheSameDemandSeriesAsAthenaGoldReaderForTheSameRows() {
        DemandSeries day = fullDay(JAN_15_2026);
        List<String[]> rows = rowsOf(day);
        jdbc.withRows(rows);
        List<Row> athenaRows = new ArrayList<>();
        rows.forEach(r -> athenaRows.add(FakeAthenaClient.row(r)));
        FakeAthenaClient athena = new FakeAthenaClient().withPages(athenaRows);

        DemandSeries fromTrino = reader.read(JAN_15_2026);
        DemandSeries fromAthena = new AthenaGoldReader(athena, "primary", null, Duration.ZERO, 5).read(JAN_15_2026);

        assertEquals(day, fromTrino);
        assertEquals(fromAthena, fromTrino);
    }

    @Test
    void acceptsAnExplicitZeroOffsetAsWellAsZ() {
        jdbc.withRow("2026-01-14T23:00:00.000+00:00", "real", "1.0", "1.0", "1.0", "12");

        DemandSeries series = reader.read(JAN_15_2026);

        assertEquals(Instant.parse("2026-01-14T23:00:00Z"), series.real().get(0).hourStartUtc());
    }

    @Test
    void noRowsGivesEmptySeries() {
        DemandSeries series = reader.read(JAN_15_2026);

        assertEquals(JAN_15_2026, series.day());
        assertTrue(series.real().isEmpty());
        assertTrue(series.forecasted().isEmpty());
        assertEverythingClosed();
    }

    @Test
    void readsTheColumnsByIndexInTheContractOrder() {
        // Same values in every numeric column would hide a swap; here every column differs.
        jdbc.withRow("2026-01-14T23:00:00.000Z", "forecasted", "300.0", "100.0", "500.0", "9");

        HourlyDemand h = reader.read(JAN_15_2026).forecasted().get(0);

        assertEquals(Megawatts.of(300.0), h.demand());
        assertEquals(Megawatts.of(100.0), h.minDemand());
        assertEquals(Megawatts.of(500.0), h.maxDemand());
        assertEquals(9, h.intervalCount());
    }

    // ---------------------------------------------------------------- criterion 3: DST days

    @Test
    void twentyFiveHourDstDayReturnsTwentyFiveRowsPerSeries() {
        DemandSeries day = fullDay(OCTOBER_25_2026);
        assertEquals(25, OCTOBER_25_2026.hours());
        jdbc.withRows(rowsOf(day));

        DemandSeries series = reader.read(OCTOBER_25_2026);

        assertEquals(25, series.real().size());
        assertEquals(25, series.forecasted().size());
        assertEquals(Instant.parse("2026-10-24T22:00:00Z"), series.real().get(0).hourStartUtc());
        assertEquals(
                Instant.parse("2026-10-25T22:00:00Z"), series.real().get(24).hourStartUtc());
        assertEquals(day, series);
    }

    @Test
    void bothOctober0200HoursStayDistinctUtcInstants() {
        jdbc.withRows(rowsOf(fullDay(OCTOBER_25_2026)));

        DemandSeries series = reader.read(OCTOBER_25_2026);

        Set<Instant> distinct = new HashSet<>();
        series.real().forEach(h -> distinct.add(h.hourStartUtc()));
        assertEquals(25, distinct.size(), "no hour may collapse onto another");
        // 02:00 CEST and 02:00 CET
        assertTrue(distinct.contains(Instant.parse("2026-10-25T00:00:00Z")));
        assertTrue(distinct.contains(Instant.parse("2026-10-25T01:00:00Z")));
    }

    @Test
    void twentyThreeHourDstDayReturnsTwentyThreeRowsPerSeries() {
        jdbc.withRows(rowsOf(fullDay(MARCH_29_2026)));

        DemandSeries series = reader.read(MARCH_29_2026);

        assertEquals(23, series.real().size());
        assertEquals(23, series.forecasted().size());
        assertEquals(fullDay(MARCH_29_2026), series);
    }

    // ---------------------------------------------------------------- criterion 3: bad cells and series

    @Test
    void nullCellFailsWithRowSeriesHourAndColumn() {
        jdbc.withRow("2026-01-14T23:00:00.000Z", "real", "1.0", "1.0", "1.0", "12")
                .withRow("2026-01-15T00:00:00.000Z", "forecasted", null, "1.0", "1.0", "12");

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> reader.read(JAN_15_2026));

        String message = e.getMessage();
        assertTrue(message.contains("row 2"), message);
        assertTrue(message.contains("series=forecasted"), message);
        assertTrue(message.contains("hour=2026-01-15T00:00:00.000Z"), message);
        assertTrue(message.contains("avg_demand_mw is NULL"), message);
    }

    @Test
    void nullCellInEveryColumnFailsNamingThatColumn() {
        String[] good = {"2026-01-14T23:00:00.000Z", "real", "1.0", "1.0", "1.0", "12"};
        for (int column = 0; column < FakeJdbc.COLUMNS.size(); column++) {
            String[] bad = good.clone();
            bad[column] = null;
            FakeJdbc oneRow = new FakeJdbc().withRow(bad);

            IllegalStateException e = assertThrows(
                    IllegalStateException.class, () -> new TrinoGoldReader(oneRow::connection).read(JAN_15_2026));

            String name = FakeJdbc.COLUMNS.get(column);
            assertTrue(e.getMessage().contains(name + " is NULL"), name + ": " + e.getMessage());
            assertTrue(e.getMessage().contains("row 1"), e.getMessage());
        }
    }

    @Test
    void unreadableValuesFailWithTheValueAndColumn() {
        IllegalStateException number = assertThrows(
                IllegalStateException.class,
                () -> readOne("2026-01-14T23:00:00.000Z", "real", "abc", "1.0", "1.0", "12"));
        assertTrue(number.getMessage().contains("avg_demand_mw"), number.getMessage());
        assertTrue(number.getMessage().contains("'abc'"), number.getMessage());
        assertTrue(number.getMessage().contains("series=real"), number.getMessage());

        IllegalStateException max = assertThrows(
                IllegalStateException.class, () -> readOne("2026-01-14T23:00:00.000Z", "real", "1.0", "1.0", "", "12"));
        assertTrue(max.getMessage().contains("max_demand_mw"), max.getMessage());

        // Trino's plain timestamp text has no offset: it must not be guessed as UTC.
        IllegalStateException time = assertThrows(
                IllegalStateException.class,
                () -> readOne("2026-01-14 23:00:00.000", "real", "1.0", "1.0", "1.0", "12"));
        assertTrue(time.getMessage().contains("hour_start_utc"), time.getMessage());
        assertTrue(time.getMessage().contains("row 1"), time.getMessage());

        IllegalStateException count = assertThrows(
                IllegalStateException.class,
                () -> readOne("2026-01-14T23:00:00.000Z", "real", "1.0", "1.0", "1.0", "twelve"));
        assertTrue(count.getMessage().contains("interval_count"), count.getMessage());
        assertTrue(count.getMessage().contains("'twelve'"), count.getMessage());
        assertTrue(count.getMessage().contains("hour=2026-01-14T23:00:00.000Z"), count.getMessage());
    }

    private DemandSeries readOne(String... cells) {
        FakeJdbc oneRow = new FakeJdbc().withRow(cells);
        return new TrinoGoldReader(oneRow::connection).read(JAN_15_2026);
    }

    @Test
    void unknownSeriesFails() {
        jdbc.withRow("2026-01-14T23:00:00.000Z", "programmed", "1.0", "1.0", "1.0", "12");

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> reader.read(JAN_15_2026));

        assertTrue(e.getMessage().contains("programmed"), e.getMessage());
        assertTrue(e.getMessage().contains("series_code"), e.getMessage());
        assertTrue(e.getMessage().contains("Gold row 1"), e.getMessage());
        assertTrue(e.getMessage().contains("2026-01-14T23:00:00.000Z"), e.getMessage());
    }

    // ---------------------------------------------------------------- criterion 3: resources closed

    @Test
    void closesConnectionStatementAndResultSetAfterARead() {
        jdbc.withRow("2026-01-14T23:00:00.000Z", "real", "1.0", "1.0", "1.0", "12");

        reader.read(JAN_15_2026);

        assertTrue(jdbc.resultSetCreated());
        assertEverythingClosed();
    }

    @Test
    void closesEverythingWhenACellFails() {
        jdbc.withRow("2026-01-14T23:00:00.000Z", "real", null, "1.0", "1.0", "12");

        assertThrows(IllegalStateException.class, () -> reader.read(JAN_15_2026));

        assertTrue(jdbc.resultSetCreated());
        assertEverythingClosed();
    }

    @Test
    void failedQueryFailsWithTheDriverMessageAndClosesEverything() {
        jdbc.failingWith(new SQLException("Query failed: Table 'iceberg.gold.fact_demand_hourly' does not exist"));

        RuntimeException e = assertThrows(RuntimeException.class, () -> reader.read(JAN_15_2026));

        assertTrue(chainMentions(e, "does not exist"), "the driver's reason must reach the caller: " + e);
        assertFalse(jdbc.resultSetCreated());
        assertEverythingClosed();
    }

    private static boolean chainMentions(Throwable e, String text) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains(text)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void reRunningTheSameDayGivesTheSameSeriesAndOpensANewConnection() {
        jdbc.withRows(rowsOf(fullDay(JAN_15_2026)));

        DemandSeries first = reader.read(JAN_15_2026);
        DemandSeries second = reader.read(JAN_15_2026);

        assertEquals(first, second);
        assertEquals(2, jdbc.connectionsOpened());
        assertEquals(2, jdbc.executedSql().size());
    }

    @Test
    void boundsTheQueryWithATimeoutBelowTheLambdaBudget() {
        FakeJdbc jdbc = new FakeJdbc();
        new TrinoGoldReader(jdbc::connection).read(JAN_15_2026);
        assertEquals(TrinoGoldReader.QUERY_TIMEOUT_SECONDS, jdbc.queryTimeoutSeconds());
        assertTrue(jdbc.queryTimeoutSeconds() > 0 && jdbc.queryTimeoutSeconds() <= 30);
    }
}
