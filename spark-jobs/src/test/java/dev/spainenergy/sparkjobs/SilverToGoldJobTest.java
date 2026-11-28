package dev.spainenergy.sparkjobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.domain.SpanishDay;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code lake.silver.ree_demand} to the gold star schema ({@code dim_date}, {@code dim_series},
 * {@code fact_demand_hourly}). Silver is built by running {@link BronzeToSilverJob} on the bronze fixtures and
 * then edited in place with Iceberg row-level SQL where a test needs a revised or partial day.
 */
class SilverToGoldJobTest {

    private static final String SILVER = "lake.silver.ree_demand";
    private static final String AUDIT = "lake.silver.load_audit";
    private static final String DIM_DATE = "lake.gold.dim_date";
    private static final String DIM_SERIES = "lake.gold.dim_series";
    private static final String FACT = "lake.gold.fact_demand_hourly";
    private static final String GOLD_AUDIT_NAME = "gold.fact_demand_hourly";
    private static final String DATASET = "demand-real-time";
    private static final Set<String> SERIES = Set.of("real", "scheduled", "forecasted", "total_scheduled");

    private static final String NORMAL_DAY = "2026-11-27";
    private static final String LONG_DAY = "2026-10-25";
    private static final String SHORT_DAY = "2026-03-29";

    @TempDir
    static Path warehouse;

    private static SparkSession spark;

    @TempDir
    Path bronzeRoot;

    @BeforeAll
    static void startSpark() {
        spark = SparkSessions.local(warehouse.toString());
        // On AWS the Glue databases are created by CDK, never by the jobs; the test plays that role.
        spark.sql("CREATE NAMESPACE IF NOT EXISTS " + SparkSessions.CATALOG + ".silver");
        spark.sql("CREATE NAMESPACE IF NOT EXISTS " + SparkSessions.CATALOG + ".gold");
    }

    @AfterAll
    static void stopSpark() {
        if (spark != null) {
            spark.stop();
        }
    }

    @AfterEach
    void dropTables() {
        for (String table : List.of(FACT, DIM_DATE, DIM_SERIES, SILVER, AUDIT)) {
            spark.sql("DROP TABLE IF EXISTS " + table + " PURGE");
        }
    }

    // ---------------------------------------------------------------- 1. normal day

    @Test
    void aggregatesNormalDayInto96HourlyRowsWithAvgMinMaxAndIntervalCount12() {
        loadSilver(NORMAL_DAY);

        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        Dataset<Row> fact = factForDay(NORMAL_DAY);
        assertEquals(96L, fact.count());
        assertEquals(
                96L, fact.select("series_code", "hour_start_utc").distinct().count(), "grain must be unique");
        assertEquals(expectedPerSeries(24), rowsPerSeries(fact));
        assertEquals(0L, fact.where("interval_count <> 12").count(), "every hour of a full day has 12 intervals");
        assertFactMatchesSilverAggregation(NORMAL_DAY);
    }

    @Test
    void writesOneDimDateRowWithIntDateKeyAnd24HoursForNormalDay() {
        loadSilver(NORMAL_DAY);

        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        List<Row> rows =
                spark.table(DIM_DATE).selectExpr("date_key", "hours_in_day").collectAsList();
        assertEquals(1, rows.size());
        assertEquals(20261127, ((Number) rows.get(0).get(0)).intValue());
        assertTrue(
                rows.get(0).get(0) instanceof Integer,
                "date_key must be an INT, was " + rows.get(0).get(0).getClass());
        assertEquals(24, ((Number) rows.get(0).get(1)).intValue());
    }

    @Test
    void writesTheFourSeriesToDimSeries() {
        loadSilver(NORMAL_DAY);

        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        List<String> codes = spark.table(DIM_SERIES).select("series_code").collectAsList().stream()
                .map(r -> r.getString(0))
                .collect(Collectors.toList());
        assertEquals(4, codes.size(), "one row per series, no duplicates: " + codes);
        assertEquals(SERIES, Set.copyOf(codes));
    }

    @Test
    void hourStartIsTruncatedUtcHourInsideTheDayWithOffset60InNovember() {
        loadSilver(NORMAL_DAY);

        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        SpanishDay day = SpanishDay.parse(NORMAL_DAY);
        Row bounds = factForDay(NORMAL_DAY)
                .selectExpr(
                        "MIN(CAST(hour_start_utc AS LONG))",
                        "MAX(CAST(hour_start_utc AS LONG))",
                        "COUNT_IF(CAST(hour_start_utc AS LONG) % 3600 <> 0)",
                        "COUNT_IF(utc_offset_minutes <> 60)",
                        "COUNT(DISTINCT local_hour)")
                .first();
        assertEquals(day.startUtc().getEpochSecond(), bounds.getLong(0), "first hour is local midnight");
        assertEquals(day.endUtc().getEpochSecond() - 3600, bounds.getLong(1), "last hour is local 23:00");
        assertEquals(0L, bounds.getLong(2), "hour_start_utc must be on the hour");
        assertEquals(0L, bounds.getLong(3), "November is CET, UTC+1");
        assertEquals(24L, bounds.getLong(4));
    }

    // ---------------------------------------------------------------- 2. DST days

    @Test
    void gives100RowsOn25HourOctoberDayWithLocalHour2Twice() {
        loadSilver(LONG_DAY);

        SilverToGoldJob.run(spark, args(LONG_DAY));

        Dataset<Row> fact = factForDay(LONG_DAY);
        assertEquals(100L, fact.count());
        assertEquals(expectedPerSeries(25), rowsPerSeries(fact));
        assertEquals(
                100L, fact.select("series_code", "hour_start_utc").distinct().count());

        // Local 02:00 CEST (+02:00) is 00:00Z; local 02:00 CET (+01:00) is 01:00Z.
        List<Row> local2 = fact.where("series_code = 'real' AND local_hour = 2")
                .selectExpr("CAST(hour_start_utc AS LONG) AS h", "utc_offset_minutes", "interval_count")
                .orderBy("h")
                .collectAsList();
        assertEquals(2, local2.size(), "local hour 2 must appear twice on the fall-back day");
        assertEquals(
                Instant.parse("2026-10-25T00:00:00Z").getEpochSecond(),
                local2.get(0).getLong(0));
        assertEquals(120, ((Number) local2.get(0).get(1)).intValue());
        assertEquals(
                Instant.parse("2026-10-25T01:00:00Z").getEpochSecond(),
                local2.get(1).getLong(0));
        assertEquals(60, ((Number) local2.get(1).get(1)).intValue());
        assertEquals(12L, ((Number) local2.get(0).get(2)).longValue());
        assertEquals(12L, ((Number) local2.get(1).get(2)).longValue());
        assertFactMatchesSilverAggregation(LONG_DAY);
    }

    @Test
    void gives92RowsOn23HourMarchDayWithoutLocalHour2() {
        loadSilver(SHORT_DAY);

        SilverToGoldJob.run(spark, args(SHORT_DAY));

        Dataset<Row> fact = factForDay(SHORT_DAY);
        assertEquals(92L, fact.count());
        assertEquals(expectedPerSeries(23), rowsPerSeries(fact));
        assertEquals(0L, fact.where("local_hour = 2").count(), "local 02:xx does not exist on the spring-forward day");
        assertFactMatchesSilverAggregation(SHORT_DAY);
    }

    @Test
    void dimDateHoursInDayIs25InOctoberAnd23InMarch() {
        loadSilver(LONG_DAY);
        loadSilver(SHORT_DAY);

        SilverToGoldJob.run(spark, args(LONG_DAY));
        SilverToGoldJob.run(spark, args(SHORT_DAY));

        Map<Integer, Integer> hoursByKey =
                spark.table(DIM_DATE).selectExpr("date_key", "hours_in_day").collectAsList().stream()
                        .collect(Collectors.toMap(
                                r -> ((Number) r.get(0)).intValue(),
                                r -> ((Number) r.get(1)).intValue(),
                                (a, b) -> {
                                    throw new AssertionError("duplicate date_key in dim_date");
                                },
                                TreeMap::new));
        assertEquals(Map.of(20261025, 25, 20260329, 23), hoursByKey);
    }

    // ---------------------------------------------------------------- 3. idempotency

    @Test
    void rerunWithUnchangedSilverLeavesAllGoldTablesIdentical() {
        loadSilver(NORMAL_DAY);
        SilverToGoldJob.run(spark, args(NORMAL_DAY));
        List<String> fact = snapshotOf(FACT);
        List<String> dimDate = snapshotOf(DIM_DATE);
        List<String> dimSeries = snapshotOf(DIM_SERIES);

        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        assertEquals(96, fact.size());
        assertEquals(fact, snapshotOf(FACT));
        assertEquals(dimDate, snapshotOf(DIM_DATE));
        assertEquals(dimSeries, snapshotOf(DIM_SERIES));
    }

    @Test
    void rerunAfterRevisedSilverValuesUpdatesTheAffectedHourRow() {
        loadSilver(NORMAL_DAY);
        SilverToGoldJob.run(spark, args(NORMAL_DAY));
        long hour = Instant.parse("2026-11-26T23:00:00Z").getEpochSecond(); // local 00:00
        Row before = realHour(hour);

        // REE revises one 5-minute value of the Real series in local hour 0.
        reloadSilver(
                NORMAL_DAY,
                "UPDATE " + SILVER + " SET demand_mw = demand_mw + 1200"
                        + " WHERE series = 'real' AND CAST(interval_start_utc AS LONG) = " + hour);
        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        assertEquals(96L, factForDay(NORMAL_DAY).count());
        Row after = realHour(hour);
        assertEquals(before.getDouble(0) + 100.0, after.getDouble(0), 1e-6, "avg moves by 1200 / 12");
        assertEquals(12L, ((Number) after.get(1)).longValue());
        assertFactMatchesSilverAggregation(NORMAL_DAY);
    }

    @Test
    void rerunAfterAnHourVanishedFromSilverDeletesThatFactRow() {
        loadSilver(NORMAL_DAY);
        SilverToGoldJob.run(spark, args(NORMAL_DAY));
        long hour = Instant.parse("2026-11-27T10:00:00Z").getEpochSecond();

        reloadSilver(
                NORMAL_DAY,
                "DELETE FROM " + SILVER + " WHERE series = 'real'"
                        + " AND CAST(date_trunc('hour', interval_start_utc) AS LONG) = " + hour);
        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        Dataset<Row> fact = factForDay(NORMAL_DAY);
        assertEquals(95L, fact.count());
        assertEquals(
                0L,
                fact.where("series_code = 'real' AND CAST(hour_start_utc AS LONG) = " + hour)
                        .count());
        assertFactMatchesSilverAggregation(NORMAL_DAY);
    }

    @Test
    void rerunAfterAWholeSeriesVanishedDeletesItsRowsForThatDay() {
        loadSilver(NORMAL_DAY);
        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        reloadSilver(NORMAL_DAY, "DELETE FROM " + SILVER + " WHERE series = 'forecasted'");
        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        Dataset<Row> fact = factForDay(NORMAL_DAY);
        assertEquals(72L, fact.count());
        assertEquals(0L, fact.where("series_code = 'forecasted'").count());
        assertFactMatchesSilverAggregation(NORMAL_DAY);
    }

    @Test
    void rerunOfOneDayNeverTouchesOtherDays() {
        loadSilver(LONG_DAY);
        loadSilver(NORMAL_DAY);
        SilverToGoldJob.run(spark, args(LONG_DAY));
        SilverToGoldJob.run(spark, args(NORMAL_DAY));
        List<String> otherDayFact = factRowsAsStrings(factForDay(LONG_DAY));

        reloadSilver(
                NORMAL_DAY,
                "UPDATE " + SILVER + " SET demand_mw = demand_mw + 500 WHERE local_date = DATE '" + NORMAL_DAY + "'");
        reloadSilver(
                NORMAL_DAY,
                "DELETE FROM " + SILVER + " WHERE local_date = DATE '" + NORMAL_DAY + "' AND local_hour = 23");
        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        assertEquals(100, otherDayFact.size());
        assertEquals(otherDayFact, factRowsAsStrings(factForDay(LONG_DAY)));
        assertEquals(92L, factForDay(NORMAL_DAY).count());
        assertEquals(192L, spark.table(FACT).count());
        assertEquals(2L, spark.table(DIM_DATE).count());
        assertEquals(4L, spark.table(DIM_SERIES).count());
        assertFactMatchesSilverAggregation(NORMAL_DAY);
    }

    @Test
    void loadingADaySilverDoesNotPullOtherSilverDaysIntoGold() {
        loadSilver(LONG_DAY);
        loadSilver(NORMAL_DAY);

        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        assertEquals(96L, spark.table(FACT).count(), "only the requested day is aggregated");
        assertEquals(1L, spark.table(DIM_DATE).count());
    }

    // ---------------------------------------------------------------- 4. no silver for the day

    @Test
    void failsWithClearErrorWhenSilverHasNoRowsForTheDayAndWritesNothing() {
        loadSilver(NORMAL_DAY); // silver exists, but not for the requested day

        MissingSilverDataException error =
                assertThrows(MissingSilverDataException.class, () -> SilverToGoldJob.run(spark, args("2026-11-26")));

        assertNotNull(error.getMessage());
        assertTrue(
                error.getMessage().contains("2026-11-26"), "message should name the day, was: " + error.getMessage());
        assertEquals(0L, rowCount(FACT));
        assertEquals(0L, rowCount(DIM_DATE));
        assertEquals(0L, goldAuditRows().size());
    }

    @Test
    void failedRunForDayWithoutSilverKeepsExistingGoldForThatDay() {
        loadSilver(NORMAL_DAY);
        SilverToGoldJob.run(spark, args(NORMAL_DAY));
        List<String> fact = snapshotOf(FACT);
        List<String> dimDate = snapshotOf(DIM_DATE);

        reloadSilver(NORMAL_DAY, "DELETE FROM " + SILVER + " WHERE local_date = DATE '" + NORMAL_DAY + "'");
        MissingSilverDataException error =
                assertThrows(MissingSilverDataException.class, () -> SilverToGoldJob.run(spark, args(NORMAL_DAY)));

        assertTrue(error.getMessage().contains(NORMAL_DAY), "message should name the day, was: " + error.getMessage());
        assertEquals(fact, snapshotOf(FACT), "gold for the day must not be wiped");
        assertEquals(dimDate, snapshotOf(DIM_DATE));
        assertEquals(1, goldAuditRows().size(), "a failed load writes no audit row");
    }

    @Test
    void failsWithMissingSilverDataWhenTheSilverTableDoesNotExist() {
        MissingSilverDataException error =
                assertThrows(MissingSilverDataException.class, () -> SilverToGoldJob.run(spark, args(NORMAL_DAY)));

        assertTrue(error.getMessage().contains(NORMAL_DAY), "message should name the day, was: " + error.getMessage());
        assertEquals(0L, rowCount(FACT));
        assertEquals(0L, rowCount(DIM_DATE));
        assertEquals(0L, goldAuditRows().size());
    }

    @Test
    void failsWithMissingSilverDataWhenTheSilverTableWasNeverWritten() {
        SilverDemandWriter.createIfMissing(spark); // table exists, no snapshot yet

        MissingSilverDataException error =
                assertThrows(MissingSilverDataException.class, () -> SilverToGoldJob.run(spark, args(NORMAL_DAY)));

        assertTrue(error.getMessage().contains(NORMAL_DAY), "message should name the day, was: " + error.getMessage());
        assertEquals(0L, rowCount(FACT));
        assertEquals(0L, rowCount(DIM_DATE));
        assertEquals(0L, goldAuditRows().size());
    }

    // ---------------------------------------------------------------- 5. partial hours

    @Test
    void writesHourWithFewerThan12IntervalsWithItsRealCount() {
        loadSilver(NORMAL_DAY);
        long hour = Instant.parse("2026-11-27T12:00:00Z").getEpochSecond();
        // Keep only the first 5 intervals (12:00-12:20Z) of that hour for the Real series.
        reloadSilver(
                NORMAL_DAY,
                "DELETE FROM " + SILVER + " WHERE series = 'real'"
                        + " AND CAST(interval_start_utc AS LONG) >= " + (hour + 5 * 300)
                        + " AND CAST(interval_start_utc AS LONG) < " + (hour + 3600));

        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        Row partial = realHour(hour);
        assertEquals(5L, ((Number) partial.get(1)).longValue(), "never padded to 12");
        Row expected = spark.sql("SELECT AVG(demand_mw), MIN(demand_mw), MAX(demand_mw) FROM " + SILVER
                        + " WHERE series = 'real' AND CAST(date_trunc('hour', interval_start_utc) AS LONG) = " + hour)
                .first();
        assertEquals(expected.getDouble(0), partial.getDouble(0), 1e-6, "avg over the 5 real intervals only");
        assertEquals(expected.getDouble(1), partial.getDouble(2), 1e-6);
        assertEquals(expected.getDouble(2), partial.getDouble(3), 1e-6);
        assertEquals(96L, factForDay(NORMAL_DAY).count());
        assertEquals(1L, factForDay(NORMAL_DAY).where("interval_count <> 12").count());
    }

    @Test
    void writesHourWithASingleIntervalWithCount1AndEqualAvgMinMax() {
        loadSilver(NORMAL_DAY);
        long hour = Instant.parse("2026-11-27T05:00:00Z").getEpochSecond();
        reloadSilver(
                NORMAL_DAY,
                "DELETE FROM " + SILVER + " WHERE series = 'scheduled'"
                        + " AND CAST(interval_start_utc AS LONG) > " + hour
                        + " AND CAST(interval_start_utc AS LONG) < " + (hour + 3600));

        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        Row row = factForDay(NORMAL_DAY)
                .where("series_code = 'scheduled' AND CAST(hour_start_utc AS LONG) = " + hour)
                .selectExpr("avg_demand_mw", "interval_count", "min_demand_mw", "max_demand_mw")
                .first();
        assertEquals(1L, ((Number) row.get(1)).longValue());
        assertEquals(row.getDouble(0), row.getDouble(2), 1e-9);
        assertEquals(row.getDouble(0), row.getDouble(3), 1e-9);
    }

    // ---------------------------------------------------------------- 6. load audit and lineage

    @Test
    void successfulGoldLoadAppendsOneAuditRowWithSourceAndGoldSnapshots() {
        loadSilver(NORMAL_DAY);
        long silverSnapshot = latestSnapshot(SILVER);
        int silverAuditRows = spark.table(AUDIT)
                .where("table_name = 'silver.ree_demand'")
                .collectAsList()
                .size();

        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        List<Row> gold = goldAuditRows();
        assertEquals(1, gold.size());
        Row row = gold.get(0);
        assertEquals(NORMAL_DAY, row.getAs("local_date").toString());
        assertEquals("silver.ree_demand", row.getAs("source_table"));
        assertEquals(silverSnapshot, ((Number) row.getAs("source_snapshot_id")).longValue());
        assertEquals(latestSnapshot(FACT), ((Number) row.getAs("snapshot_id")).longValue());
        assertEquals(96L, ((Number) row.getAs("rows_written")).longValue());
        assertEquals(
                silverAuditRows,
                spark.table(AUDIT)
                        .where("table_name = 'silver.ree_demand'")
                        .collectAsList()
                        .size(),
                "the gold load must not add or change silver audit rows");
    }

    @Test
    void goldAuditSourceSnapshotLeadsToSilverAuditRowWithBronzeHash() throws Exception {
        loadSilver(NORMAL_DAY);

        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        long source = ((Number) goldAuditRows().get(0).getAs("source_snapshot_id")).longValue();
        List<Row> silverRow = spark.table(AUDIT)
                .where("table_name = 'silver.ree_demand' AND snapshot_id = " + source)
                .collectAsList();
        assertEquals(1, silverRow.size(), "source_snapshot_id must match exactly one silver audit row");
        assertEquals(
                sha256Hex(bronzeFile(bronzeRoot, NORMAL_DAY)), silverRow.get(0).getAs("bronze_sha256"));
    }

    @Test
    void goldLineageReachesTheBronzeFileOfItsOwnDayWhenSilverLastLoadedAnotherDay() throws Exception {
        loadSilver(LONG_DAY);
        loadSilver(NORMAL_DAY); // silver's current snapshot now comes from another day's load

        SilverToGoldJob.run(spark, args(LONG_DAY));

        long source = ((Number) goldAuditRows().get(0).getAs("source_snapshot_id")).longValue();
        List<Row> silverRow = spark.table(AUDIT)
                .where("table_name = 'silver.ree_demand' AND snapshot_id = " + source)
                .collectAsList();
        assertEquals(1, silverRow.size(), "source_snapshot_id must match exactly one silver audit row");
        assertEquals(LONG_DAY, silverRow.get(0).getAs("local_date").toString());
        assertEquals(
                sha256Hex(bronzeFile(bronzeRoot, LONG_DAY)), silverRow.get(0).getAs("bronze_sha256"));
        assertEquals(100L, factForDay(LONG_DAY).count());
    }

    @Test
    void failsWithMissingSilverDataWhenTheDayHasNoSilverAuditRow() {
        loadSilver(NORMAL_DAY);
        spark.sql("DELETE FROM " + AUDIT + " WHERE local_date = DATE '" + NORMAL_DAY + "'");

        MissingSilverDataException error =
                assertThrows(MissingSilverDataException.class, () -> SilverToGoldJob.run(spark, args(NORMAL_DAY)));

        assertTrue(error.getMessage().contains(NORMAL_DAY), "message should name the day, was: " + error.getMessage());
        assertEquals(0L, rowCount(FACT));
    }

    @Test
    void silverAuditRowsKeepBronzeColumnsAndHaveNullSourceColumns() {
        loadSilver(NORMAL_DAY);
        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        List<Row> silverRows =
                spark.table(AUDIT).where("table_name = 'silver.ree_demand'").collectAsList();
        assertEquals(1, silverRows.size());
        Row row = silverRows.get(0);
        assertNotNull(row.getAs("bronze_path"));
        assertNotNull(row.getAs("bronze_sha256"));
        assertNull(row.getAs("source_table"));
        assertNull(row.getAs("source_snapshot_id"));
    }

    @Test
    void goldAuditRowsWrittenIsRowsOfTheDayNotRowsChanged() {
        loadSilver(LONG_DAY);
        loadSilver(NORMAL_DAY);
        SilverToGoldJob.run(spark, args(LONG_DAY));
        SilverToGoldJob.run(spark, args(NORMAL_DAY));
        long hour = Instant.parse("2026-11-27T10:00:00Z").getEpochSecond();
        reloadSilver(
                NORMAL_DAY,
                "DELETE FROM " + SILVER + " WHERE series = 'real'"
                        + " AND CAST(date_trunc('hour', interval_start_utc) AS LONG) = " + hour);
        long revisedSilverSnapshot = latestSnapshot(SILVER);

        SilverToGoldJob.run(spark, args(NORMAL_DAY));

        List<Row> rows = goldAuditRows();
        assertEquals(3, rows.size(), "each successful load appends one row and keeps the previous ones");
        assertEquals(100L, ((Number) rows.get(0).getAs("rows_written")).longValue());
        assertEquals(96L, ((Number) rows.get(1).getAs("rows_written")).longValue());
        Row last = rows.get(2);
        assertEquals(NORMAL_DAY, last.getAs("local_date").toString());
        assertEquals(95L, ((Number) last.getAs("rows_written")).longValue());
        assertEquals(revisedSilverSnapshot, ((Number) last.getAs("source_snapshot_id")).longValue());
        assertEquals(latestSnapshot(FACT), ((Number) last.getAs("snapshot_id")).longValue());
    }

    // ---------------------------------------------------------------- helpers

    private void loadSilver(String date) {
        copyFixture(date);
        BronzeToSilverJob.run(spark, silverArgs(date));
    }

    /**
     * Simulates a silver reload of the day (REE revised or dropped values): applies the change and appends the
     * audit row, as {@link BronzeToSilverJob} does. Gold reads the snapshot of the day's latest audited load, so an
     * edit without its audit row would be invisible to gold.
     */
    private static void reloadSilver(String date, String sql) {
        spark.sql(sql);
        LoadAudit.append(
                spark,
                new LoadAudit.Entry(
                        "silver.ree_demand",
                        SpanishDay.parse(date),
                        Instant.now(),
                        new LoadAudit.BronzeFile("test-edit", "test-edit"),
                        spark.table(SILVER)
                                .where("local_date = DATE '" + date + "'")
                                .count(),
                        LoadAudit.latestSnapshotId(spark, SILVER)));
    }

    private static String[] args(String date) {
        return new String[] {"--date", date, "--catalog", "hadoop", "--warehouse", warehouse.toString()};
    }

    private String[] silverArgs(String date) {
        return new String[] {
            "--date",
            date,
            "--bronze-root",
            bronzeRoot.toString(),
            "--catalog",
            "hadoop",
            "--warehouse",
            warehouse.toString()
        };
    }

    private static Path bronzeFile(Path root, String date) {
        return root.resolve("bronze/ree/" + DATASET + "/date=" + date + "/" + DATASET + ".json");
    }

    private void copyFixture(String date) {
        try {
            Path resourceRoot = Path.of(
                            SilverToGoldJobTest.class.getResource("/bronze").toURI())
                    .getParent();
            Path target = bronzeFile(bronzeRoot, date);
            Files.createDirectories(target.getParent());
            Files.copy(bronzeFile(resourceRoot, date), target);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The fact with a {@code series_code} column. The fact may carry {@code series_code} directly or a
     * surrogate key into {@code dim_series}; in the latter case it is resolved through the dimension.
     */
    private static Dataset<Row> fact() {
        Dataset<Row> fact = spark.table(FACT);
        Set<String> factColumns = Set.of(fact.columns());
        if (factColumns.contains("series_code")) {
            return fact;
        }
        Dataset<Row> dim = spark.table(DIM_SERIES);
        String key = Arrays.stream(dim.columns())
                .filter(c -> c.startsWith("series") && factColumns.contains(c))
                .findFirst()
                .orElseThrow(() -> new AssertionError("fact has no series_code nor a key into dim_series"));
        return fact.join(dim.select(key, "series_code"), key);
    }

    private static Dataset<Row> factForDay(String date) {
        return fact().where("date_key = " + date.replace("-", ""));
    }

    private static Row realHour(long hourEpoch) {
        return factForDay(dayOf(hourEpoch))
                .where("series_code = 'real' AND CAST(hour_start_utc AS LONG) = " + hourEpoch)
                .selectExpr("avg_demand_mw", "interval_count", "min_demand_mw", "max_demand_mw")
                .first();
    }

    private static String dayOf(long epochSecond) {
        return Instant.ofEpochSecond(epochSecond)
                .atZone(SpanishDay.ZONE)
                .toLocalDate()
                .toString();
    }

    /** Fact rows of the day must equal a fresh aggregation of silver by (series, UTC hour). */
    private static void assertFactMatchesSilverAggregation(String date) {
        Map<String, double[]> expected = spark
                .sql("SELECT series, CAST(date_trunc('hour', interval_start_utc) AS LONG),"
                        + " AVG(demand_mw), MIN(demand_mw), MAX(demand_mw), COUNT(*) FROM " + SILVER
                        + " WHERE local_date = DATE '" + date + "' GROUP BY 1, 2")
                .collectAsList()
                .stream()
                .collect(Collectors.toMap(
                        r -> r.getString(0) + "@" + r.getLong(1),
                        r -> new double[] {r.getDouble(2), r.getDouble(3), r.getDouble(4), r.getLong(5)},
                        (a, b) -> a,
                        TreeMap::new));
        Map<String, double[]> actual = factForDay(date)
                .selectExpr(
                        "series_code",
                        "CAST(hour_start_utc AS LONG)",
                        "CAST(avg_demand_mw AS DOUBLE)",
                        "CAST(min_demand_mw AS DOUBLE)",
                        "CAST(max_demand_mw AS DOUBLE)",
                        "CAST(interval_count AS LONG)")
                .collectAsList()
                .stream()
                .collect(Collectors.toMap(
                        r -> r.getString(0) + "@" + r.getLong(1),
                        r -> new double[] {r.getDouble(2), r.getDouble(3), r.getDouble(4), r.getLong(5)},
                        (a, b) -> {
                            throw new AssertionError("duplicate (series, hour_start_utc) in fact");
                        },
                        TreeMap::new));
        assertEquals(new TreeSet<>(expected.keySet()), new TreeSet<>(actual.keySet()), "fact keys for " + date);
        expected.forEach((key, e) -> {
            double[] a = actual.get(key);
            assertEquals(e[0], a[0], 1e-6, "avg_demand_mw " + key);
            assertEquals(e[1], a[1], 1e-6, "min_demand_mw " + key);
            assertEquals(e[2], a[2], 1e-6, "max_demand_mw " + key);
            assertEquals(e[3], a[3], 0.0, "interval_count " + key);
        });
    }

    private static Map<String, Long> expectedPerSeries(long perSeries) {
        return SERIES.stream().collect(Collectors.toMap(s -> s, s -> perSeries, (a, b) -> a, TreeMap::new));
    }

    private static Map<String, Long> rowsPerSeries(Dataset<Row> fact) {
        return fact.groupBy("series_code").count().collectAsList().stream()
                .collect(Collectors.toMap(r -> r.getString(0), r -> r.getLong(1), (a, b) -> a, TreeMap::new));
    }

    /** All rows of a table as sorted strings, to compare a whole table before and after a run. */
    private static List<String> snapshotOf(String table) {
        return factRowsAsStrings(spark.table(table));
    }

    private static List<String> factRowsAsStrings(Dataset<Row> rows) {
        return rows.collectAsList().stream().map(Row::toString).sorted().collect(Collectors.toList());
    }

    private static List<Row> goldAuditRows() {
        if (!spark.catalog().tableExists(AUDIT)) {
            return List.of();
        }
        return spark.sql("SELECT * FROM " + AUDIT + " WHERE table_name = '" + GOLD_AUDIT_NAME + "'"
                        + " ORDER BY loaded_at_utc, snapshot_id")
                .collectAsList();
    }

    /**
     * The table's current snapshot, read independently of {@link LoadAudit#currentSnapshotId}: the newest entry of
     * the {@code history} metadata table that is an ancestor of the current state (so a rollback is respected).
     * Docs: https://iceberg.apache.org/docs/latest/spark-queries/#history
     */
    private static long latestSnapshot(String table) {
        return spark.sql("SELECT snapshot_id FROM " + table + ".history WHERE is_current_ancestor"
                        + " ORDER BY made_current_at DESC LIMIT 1")
                .first()
                .getLong(0);
    }

    private static long rowCount(String table) {
        return spark.catalog().tableExists(table) ? spark.table(table).count() : 0L;
    }

    private static String sha256Hex(Path file) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
        return HexFormat.of().formatHex(digest);
    }
}
