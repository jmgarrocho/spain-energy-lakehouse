package dev.spainenergy.sparkjobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.domain.SpanishDay;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Bronze (raw REE JSON) to {@code lake.silver.ree_demand} (Iceberg). One shared local SparkSession for the
 * class; each test gets a fresh bronze root and the table is dropped afterwards.
 */
class BronzeToSilverJobTest {

    private static final String TABLE = "lake.silver.ree_demand";
    private static final String AUDIT = "lake.silver.load_audit";
    private static final String DATASET = "demand-real-time";
    private static final List<String> SERIES = List.of("real", "scheduled", "forecasted", "total_scheduled");

    @TempDir
    static Path warehouse;

    private static SparkSession spark;

    @TempDir
    Path bronzeRoot;

    @BeforeAll
    static void startSpark() {
        spark = SparkSessions.local(warehouse.toString());
        // On AWS the Glue database is created by CDK (#5), never by the job; the test plays that role.
        spark.sql("CREATE NAMESPACE IF NOT EXISTS " + SparkSessions.CATALOG + ".silver");
    }

    @AfterAll
    static void stopSpark() {
        if (spark != null) {
            spark.stop();
        }
    }

    @AfterEach
    void dropTable() {
        spark.sql("DROP TABLE IF EXISTS " + TABLE + " PURGE");
        spark.sql("DROP TABLE IF EXISTS " + AUDIT + " PURGE");
    }

    // ---------------------------------------------------------------- happy path

    @Test
    void writesOneRowPerSeriesAndFiveMinuteIntervalWith288RowsPerSeries() {
        copyFixture("2026-11-27");

        BronzeToSilverJob.run(spark, args("2026-11-27"));

        StructType schema = spark.table(TABLE).schema();
        assertColumn(schema, "series", DataTypes.StringType);
        assertColumn(schema, "interval_start_utc", DataTypes.TimestampType);
        assertColumn(schema, "local_date", DataTypes.DateType);
        assertColumn(schema, "local_hour", DataTypes.IntegerType);
        assertColumn(schema, "demand_mw", DataTypes.DoubleType);
        assertColumn(schema, "source_last_update_utc", DataTypes.TimestampType);

        assertEquals(expectedCounts(288), rowsPerSeries());
        assertEquals(4L * 288, distinctGrainKeys(), "grain (series, interval_start_utc) must be unique");
        assertAllInsideUtcBounds("2026-11-27");
    }

    @Test
    void storesIntervalsInUtcWithMadridLocalDateAndHour() {
        copyFixture("2026-11-27");

        BronzeToSilverJob.run(spark, args("2026-11-27"));

        // First Real value in bronze: 2026-11-27T00:00:00.000+01:00, 29499, last-update 2026-11-28T02:37:05+01:00
        Row first = spark.sql("SELECT CAST(local_date AS STRING), local_hour, demand_mw,"
                        + " CAST(source_last_update_utc AS LONG) FROM " + TABLE
                        + " WHERE series = 'real' AND CAST(interval_start_utc AS LONG) = "
                        + Instant.parse("2026-11-26T23:00:00Z").getEpochSecond())
                .collectAsList()
                .get(0);
        assertEquals("2026-11-27", first.getString(0));
        assertEquals(0, first.getInt(1));
        assertEquals(29499.0, first.getDouble(2), 1e-9);
        assertEquals(Instant.parse("2026-11-28T01:37:05Z").getEpochSecond(), first.getLong(3));

        // Last interval of the day: 23:55 local = 22:55 UTC, still local_date 2026-11-27 and local_hour 23
        Row last = spark.sql("SELECT CAST(local_date AS STRING), local_hour FROM " + TABLE
                        + " WHERE series = 'real' AND CAST(interval_start_utc AS LONG) = "
                        + Instant.parse("2026-11-27T22:55:00Z").getEpochSecond())
                .collectAsList()
                .get(0);
        assertEquals("2026-11-27", last.getString(0));
        assertEquals(23, last.getInt(1));

        // Every row belongs to the requested local day, with an hour in 0-23
        assertEquals(1L, spark.sql("SELECT DISTINCT local_date FROM " + TABLE).count());
        Row hours = spark.sql("SELECT MIN(local_hour), MAX(local_hour), COUNT(DISTINCT local_hour) FROM " + TABLE)
                .first();
        assertEquals(0, hours.getInt(0));
        assertEquals(23, hours.getInt(1));
        assertEquals(24L, hours.getLong(2));
    }

    // ---------------------------------------------------------------- DST

    @Test
    void gives300RowsPerSeriesOnThe25HourDayWithLocalHour02Twice() {
        copyFixture("2026-10-25");

        BronzeToSilverJob.run(spark, args("2026-10-25"));

        assertEquals(expectedCounts(300), rowsPerSeries());
        assertEquals(4L * 300, distinctGrainKeys(), "interval_start_utc must be distinct per series");
        assertAllInsideUtcBounds("2026-10-25");

        // Local 02:xx happens twice: 02:00+02:00 (00:00 UTC) and 02:00+01:00 (01:00 UTC), 12 intervals each
        List<Row> utcHoursForLocal02 = spark.sql("SELECT HOUR(interval_start_utc) AS h, COUNT(*) AS n FROM " + TABLE
                        + " WHERE series = 'real' AND local_hour = 2 GROUP BY HOUR(interval_start_utc) ORDER BY h")
                .collectAsList();
        assertEquals(2, utcHoursForLocal02.size());
        assertEquals(0, utcHoursForLocal02.get(0).getInt(0));
        assertEquals(12L, utcHoursForLocal02.get(0).getLong(1));
        assertEquals(1, utcHoursForLocal02.get(1).getInt(0));
        assertEquals(12L, utcHoursForLocal02.get(1).getLong(1));

        assertEquals(
                1L,
                spark.sql("SELECT DISTINCT local_date FROM " + TABLE).count(),
                "all 25 hours belong to local date 2026-10-25");
    }

    @Test
    void gives276RowsPerSeriesOnThe23HourDay() {
        copyFixture("2026-03-29");

        BronzeToSilverJob.run(spark, args("2026-03-29"));

        assertEquals(expectedCounts(276), rowsPerSeries());
        assertEquals(4L * 276, distinctGrainKeys());
        assertAllInsideUtcBounds("2026-03-29");
        assertEquals(
                0L,
                spark.sql("SELECT * FROM " + TABLE + " WHERE local_hour = 2").count(),
                "local 02:xx does not exist on the spring-forward day");
    }

    // ---------------------------------------------------------------- idempotency

    @Test
    void rerunForSameDayDoesNotDuplicateRows() {
        copyFixture("2026-11-27");

        BronzeToSilverJob.run(spark, args("2026-11-27"));
        long afterFirst = spark.table(TABLE).count();
        double sumAfterFirst = sumDemand("1 = 1");

        BronzeToSilverJob.run(spark, args("2026-11-27"));

        assertEquals(4L * 288, afterFirst);
        assertEquals(afterFirst, spark.table(TABLE).count());
        assertEquals(sumAfterFirst, sumDemand("1 = 1"), 1e-6);
        assertEquals(afterFirst, distinctGrainKeys());
    }

    @Test
    void rerunWithReingestedBronzeReflectsLatestValues() {
        copyFixture("2026-11-27");
        BronzeToSilverJob.run(spark, args("2026-11-27"));

        replaceInBronze(
                "2026-11-27",
                "{\"value\":29499,\"percentage\":0.25245186136071884,\"datetime\":\"2026-11-27T00:00:00.000+01:00\"}",
                "{\"value\":30000,\"percentage\":0.25245186136071884,\"datetime\":\"2026-11-27T00:00:00.000+01:00\"}");
        BronzeToSilverJob.run(spark, args("2026-11-27"));

        assertEquals(4L * 288, spark.table(TABLE).count());
        List<Row> changed = spark.sql("SELECT demand_mw FROM " + TABLE
                        + " WHERE series = 'real' AND CAST(interval_start_utc AS LONG) = "
                        + Instant.parse("2026-11-26T23:00:00Z").getEpochSecond())
                .collectAsList();
        assertEquals(1, changed.size());
        assertEquals(30000.0, changed.get(0).getDouble(0), 1e-9);
    }

    @Test
    void rerunOfOneDayLeavesOtherDaysUntouched() {
        copyFixture("2026-11-27");
        copyFixture("2026-10-25");
        BronzeToSilverJob.run(spark, args("2026-10-25"));
        BronzeToSilverJob.run(spark, args("2026-11-27"));
        String otherDay = "local_date = DATE '2026-10-25'";
        long otherDayRows = spark.table(TABLE).where(otherDay).count();
        double otherDaySum = sumDemand(otherDay);

        replaceInBronze(
                "2026-11-27",
                "{\"value\":29499,\"percentage\":0.25245186136071884,\"datetime\":\"2026-11-27T00:00:00.000+01:00\"}",
                "{\"value\":30000,\"percentage\":0.25245186136071884,\"datetime\":\"2026-11-27T00:00:00.000+01:00\"}");
        BronzeToSilverJob.run(spark, args("2026-11-27"));

        assertEquals(4L * 300, otherDayRows);
        assertEquals(otherDayRows, spark.table(TABLE).where(otherDay).count());
        assertEquals(otherDaySum, sumDemand(otherDay), 1e-6);
        assertEquals(4L * 300 + 4L * 288, spark.table(TABLE).count());
    }

    @Test
    void rerunDeletesIntervalsNoLongerInBronzeForThatDayOnly() {
        copyFixture("2026-10-25");
        copyFixture("2026-11-27");
        BronzeToSilverJob.run(spark, args("2026-10-25"));
        BronzeToSilverJob.run(spark, args("2026-11-27"));

        writeBronze("2026-11-27", reeJson(value("23921", "2026-11-27T00:00:00.000+01:00")));
        BronzeToSilverJob.run(spark, args("2026-11-27"));

        // One interval left per series: the other 287 of each are deleted.
        assertEquals(
                4L, spark.table(TABLE).where("local_date = DATE '2026-11-27'").count());
        assertEquals(
                4L * 300,
                spark.table(TABLE).where("local_date = DATE '2026-10-25'").count());
    }

    // ---------------------------------------------------------------- load audit

    @Test
    void eachLoadAppendsOneAuditRowWithBronzeHashAndSnapshot() throws Exception {
        copyFixture("2026-11-27");
        Instant before = Instant.now();

        BronzeToSilverJob.run(spark, args("2026-11-27"));

        List<Row> audit = auditRows();
        assertEquals(1, audit.size());
        Row row = audit.get(0);
        assertEquals("silver.ree_demand", row.getAs("table_name"));
        assertEquals("2026-11-27", row.getAs("local_date").toString());
        assertTrue(((String) row.getAs("bronze_path")).endsWith("date=2026-11-27/" + DATASET + ".json"));
        assertEquals(sha256Hex(bronzeFile(bronzeRoot, "2026-11-27")), row.getAs("bronze_sha256"));
        assertEquals(4L * 288, (long) row.getAs("rows_written"));
        long latestSnapshot = spark.sql(
                        "SELECT snapshot_id FROM " + TABLE + ".snapshots ORDER BY committed_at DESC LIMIT 1")
                .first()
                .getLong(0);
        assertEquals(latestSnapshot, (long) row.getAs("snapshot_id"));
        assertTrue(!((Timestamp) row.getAs("loaded_at_utc")).toInstant().isBefore(before.minusSeconds(1)));
    }

    @Test
    void rerunAppendsASecondAuditRowAndKeepsTheFirst() throws Exception {
        copyFixture("2026-11-27");
        BronzeToSilverJob.run(spark, args("2026-11-27"));
        String firstHash = sha256Hex(bronzeFile(bronzeRoot, "2026-11-27"));

        writeBronze("2026-11-27", reeJson(value("23921", "2026-11-27T00:00:00.000+01:00")));
        BronzeToSilverJob.run(spark, args("2026-11-27"));

        List<Row> audit = auditRows();
        assertEquals(2, audit.size());
        assertEquals(firstHash, audit.get(0).getAs("bronze_sha256"));
        assertEquals(4L * 288, (long) audit.get(0).getAs("rows_written"));
        assertEquals(
                sha256Hex(bronzeFile(bronzeRoot, "2026-11-27")), audit.get(1).getAs("bronze_sha256"));
        assertEquals(4L, (long) audit.get(1).getAs("rows_written"));
        assertNotEquals(
                (String) audit.get(0).getAs("bronze_sha256"), audit.get(1).getAs("bronze_sha256"));
    }

    @Test
    void failedLoadWritesNoAuditRow() {
        writeBronze(
                "2026-11-27",
                reeJson(value("23921", "2026-11-27T00:00:00.000+01:00"), value("-1", "2026-11-27T00:05:00.000+01:00")));

        assertInvalid("negative demand");

        assertTrue(!spark.catalog().tableExists(AUDIT) || spark.table(AUDIT).count() == 0);
    }

    // ---------------------------------------------------------------- incomplete day

    @Test
    void failsNamingMissingDatasetAndWritesNothing() {
        copyFixture("2026-11-27"); // bronze exists, but not for the requested day
        BronzeToSilverJob.run(spark, args("2026-11-27")); // the table exists, so "writes nothing" is not trivial

        RuntimeException error = assertThrows(
                IncompleteBronzeDayException.class, () -> BronzeToSilverJob.run(spark, args("2026-11-26")));

        assertNotNull(error.getMessage());
        assertTrue(
                error.getMessage().contains(DATASET),
                "message should name the missing dataset, was: " + error.getMessage());
        assertEquals(4L * 288, silverRowCount());
        assertEquals(
                0L, spark.table(TABLE).where("local_date = DATE '2026-11-26'").count());
    }

    // ---------------------------------------------------------------- bad input

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{this is not json",
                "",
                "{\"data\":{\"type\":\"Demanda nacional en tiempo real\"}}",
                "{\"errors\":[{\"code\":500,\"detail\":\"Internal error\"}]}",
                "[1,2,3]"
            })
    void failsOnBronzeThatIsNotValidReeJsonAndWritesNothing(String content) {
        writeBronze("2026-11-27", content);

        assertThrows(InvalidBronzeDataException.class, () -> BronzeToSilverJob.run(spark, args("2026-11-27")));

        assertEquals(0L, silverRowCount());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "2026-11-28T00:00:00.000+01:00", // first instant of the next day (end is exclusive)
                "2026-11-26T23:55:00.000+01:00", // last interval of the previous day
                "2026-11-27T23:00:00.000Z" // same instant as next local midnight, written with a Z offset
            })
    void failsOnValueOutsideDayUtcBoundsAndWritesNothing(String outsideDatetime) {
        writeBronze(
                "2026-11-27",
                reeJson(value("23921", "2026-11-27T00:00:00.000+01:00"), value("23900", outsideDatetime)));

        assertInvalid("outside");

        assertEquals(0L, silverRowCount(), "no partial day: the valid row must not be written either");
    }

    @Test
    void failsOnNegativeDemandAndWritesNothing() {
        writeBronze(
                "2026-11-27",
                reeJson(value("23921", "2026-11-27T00:00:00.000+01:00"), value("-1", "2026-11-27T00:05:00.000+01:00")));

        assertInvalid("negative demand");

        assertEquals(0L, silverRowCount(), "no partial day: the valid row must not be written either");
    }

    @Test
    void failsOnNullDemandAndWritesNothing() {
        writeBronze(
                "2026-11-27",
                reeJson(
                        value("23921", "2026-11-27T00:00:00.000+01:00"),
                        value("null", "2026-11-27T00:05:00.000+01:00")));

        assertInvalid("null demand");

        assertEquals(0L, silverRowCount(), "no partial day: the valid row must not be written either");
    }

    @Test
    void failedRerunWithBadBronzeKeepsPreviousRowsForThatDay() {
        copyFixture("2026-11-27");
        BronzeToSilverJob.run(spark, args("2026-11-27"));
        double sumBefore = sumDemand("1 = 1");

        replaceInBronze(
                "2026-11-27",
                "{\"value\":29499,\"percentage\":0.25245186136071884,\"datetime\":\"2026-11-27T00:00:00.000+01:00\"}",
                "{\"value\":-5,\"percentage\":0.25245186136071884,\"datetime\":\"2026-11-27T00:00:00.000+01:00\"}");

        assertInvalid("negative demand");

        assertEquals(4L * 288, spark.table(TABLE).count());
        assertEquals(sumBefore, sumDemand("1 = 1"), 1e-6);
    }

    @Test
    void failsOnUnknownSeriesAndWritesNothing() {
        writeBronze(
                "2026-11-27",
                reeJson(value("23921", "2026-11-27T00:00:00.000+01:00"))
                        .replace("\"type\":\"Real\"", "\"type\":\"Real-time\""));

        assertInvalid("unknown series");

        assertEquals(0L, silverRowCount());
    }

    @Test
    void failsOnIntervalOffTheFiveMinuteGridAndWritesNothing() {
        writeBronze(
                "2026-11-27",
                reeJson(
                        value("23921", "2026-11-27T00:00:00.000+01:00"),
                        value("23900", "2026-11-27T00:03:00.000+01:00")));

        assertInvalid("5-minute grid");

        assertEquals(0L, silverRowCount());
    }

    @Test
    void failsOnUnparseableLastUpdateAndWritesNothing() {
        writeBronze(
                "2026-11-27",
                reeJson(value("23921", "2026-11-27T00:00:00.000+01:00"))
                        .replace(
                                "\"last-update\":\"2026-11-28T02:37:05.000+01:00\",\"values\"",
                                "\"last-update\":\"yesterday\",\"values\""));

        assertInvalid("last-update");

        assertEquals(0L, silverRowCount());
    }

    @Test
    void failsOnMissingSeriesAndKeepsPreviousRowsForThatDay() {
        copyFixture("2026-11-27");
        BronzeToSilverJob.run(spark, args("2026-11-27"));
        String forecasted = "{\"type\":\"Forecasted\"";
        Path target = bronzeFile(bronzeRoot, "2026-11-27");
        try {
            String json = Files.readString(target, StandardCharsets.UTF_8);
            assertTrue(json.contains(forecasted), "fixture should contain the Forecasted series");
            // Drop the whole Forecasted object (it is followed by the next series), so nothing else is wrong.
            int start = json.indexOf(forecasted);
            int end = json.indexOf("{\"type\":", start + 1);
            Files.writeString(target, json.substring(0, start) + json.substring(end), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        assertInvalid("missing series [forecasted]");

        assertEquals(expectedCounts(288), rowsPerSeries(), "a failed run must not delete the missing series");
    }

    // ---------------------------------------------------------------- helpers

    private void assertInvalid(String problem) {
        InvalidBronzeDataException error =
                assertThrows(InvalidBronzeDataException.class, () -> BronzeToSilverJob.run(spark, args("2026-11-27")));
        assertTrue(
                error.getMessage().contains(problem),
                "message should mention '" + problem + "', was: " + error.getMessage());
    }

    private String[] args(String date) {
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
                            BronzeToSilverJobTest.class.getResource("/bronze").toURI())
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

    private void writeBronze(String date, String content) {
        try {
            Path target = bronzeFile(bronzeRoot, date);
            Files.createDirectories(target.getParent());
            Files.writeString(target, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void replaceInBronze(String date, String from, String to) {
        try {
            Path target = bronzeFile(bronzeRoot, date);
            String json = Files.readString(target, StandardCharsets.UTF_8);
            assertTrue(json.contains(from), "fixture text to replace not found");
            Files.writeString(target, json.replace(from, to), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String value(String value, String datetime) {
        return "{\"value\":" + value + ",\"percentage\":0.25,\"datetime\":\"" + datetime + "\"}";
    }

    /** REE response with the given values in the Real series and one valid value in each other series. */
    private static String reeJson(String... realValues) {
        String other = value("23000", "2026-11-27T00:00:00.000+01:00");
        return "{\"data\":{\"type\":\"Demanda nacional en tiempo real\",\"id\":\"dem15\",\"attributes\":"
                + "{\"title\":\"Demanda nacional en tiempo real\",\"last-update\":\"2026-11-28T02:37:05.000+01:00\"}},"
                + "\"included\":["
                + series("Real", String.join(",", realValues)) + ","
                + series("Scheduled", other) + ","
                + series("Forecasted", other) + ","
                + series("Total scheduled", other) + "]}";
    }

    private static String series(String type, String values) {
        return "{\"type\":\"" + type + "\",\"id\":\"" + type + "\",\"attributes\":{\"title\":\"" + type + "\","
                + "\"last-update\":\"2026-11-28T02:37:05.000+01:00\",\"values\":[" + values + "]}}";
    }

    private static Map<String, Long> expectedCounts(long perSeries) {
        return SERIES.stream().collect(Collectors.toMap(s -> s, s -> perSeries, (a, b) -> a, TreeMap::new));
    }

    private static Map<String, Long> rowsPerSeries() {
        return spark.sql("SELECT series, COUNT(*) FROM " + TABLE + " GROUP BY series").collectAsList().stream()
                .collect(Collectors.toMap(r -> r.getString(0), r -> r.getLong(1), (a, b) -> a, TreeMap::new));
    }

    private static long distinctGrainKeys() {
        return spark.sql("SELECT DISTINCT series, interval_start_utc FROM " + TABLE)
                .count();
    }

    private static double sumDemand(String where) {
        return spark.sql("SELECT SUM(demand_mw) FROM " + TABLE + " WHERE " + where)
                .first()
                .getDouble(0);
    }

    private static void assertAllInsideUtcBounds(String date) {
        SpanishDay day = SpanishDay.parse(date);
        Row bounds = spark.sql("SELECT MIN(CAST(interval_start_utc AS LONG)), MAX(CAST(interval_start_utc AS LONG)),"
                        + " COUNT_IF(interval_start_utc IS NULL) FROM " + TABLE)
                .first();
        assertEquals(day.startUtc().getEpochSecond(), bounds.getLong(0), "first interval is local midnight");
        assertTrue(bounds.getLong(1) < day.endUtc().getEpochSecond(), "last interval is before next midnight");
        assertEquals(day.endUtc().getEpochSecond() - 300, bounds.getLong(1), "last interval is 23:55 local");
        assertEquals(0L, bounds.getLong(2));
    }

    private static List<Row> auditRows() {
        return spark.sql("SELECT * FROM " + AUDIT + " ORDER BY loaded_at_utc, snapshot_id")
                .collectAsList();
    }

    private static String sha256Hex(Path file) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
        return HexFormat.of().formatHex(digest);
    }

    private static long silverRowCount() {
        if (!spark.catalog().tableExists(TABLE)) {
            return 0L;
        }
        return spark.table(TABLE).count();
    }

    private static void assertColumn(StructType schema, String name, DataType type) {
        Set<String> names = Set.of(schema.fieldNames());
        assertTrue(names.contains(name), "missing column " + name + " in " + names);
        assertEquals(type, schema.apply(name).dataType(), "type of " + name);
    }
}
