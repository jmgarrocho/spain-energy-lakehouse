package dev.spainenergy.sparkjobs;

import static org.apache.spark.sql.functions.col;
import static org.apache.spark.sql.functions.count;
import static org.apache.spark.sql.functions.lit;
import static org.apache.spark.sql.functions.sum;
import static org.apache.spark.sql.functions.when;

import dev.spainenergy.domain.SpanishDay;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;

/**
 * {@code silver.ree_demand} for one Spanish day to the gold star schema ({@code dim_date}, {@code dim_series},
 * {@code fact_demand_hourly}). Silver is read at a pinned snapshot, so the audit row names exactly the silver
 * version gold was built from. A day missing in silver fails the job before any write; re-running a day makes
 * the day in gold equal to the current silver, never duplicates it.
 *
 * <p>Usage: {@code --date 2026-11-27 --catalog glue --warehouse s3://<bucket>} (table locations: see
 * {@link BronzeToSilverJob}).
 */
public final class SilverToGoldJob {

    static final String AUDIT_TABLE_NAME = "gold.fact_demand_hourly";
    static final String SOURCE_TABLE_NAME = "silver.ree_demand";

    /** Arguments: {@code --date YYYY-MM-DD --catalog hadoop|glue --warehouse <uri>}; no bronze root. */
    public record Args(SpanishDay day, CatalogType catalog, String warehouse) {

        private static final Set<String> KEYS = Set.of("--date", "--catalog", "--warehouse");

        public Args {
            Objects.requireNonNull(day, "day");
            Objects.requireNonNull(catalog, "catalog");
            Objects.requireNonNull(warehouse, "warehouse");
        }

        /** @throws IllegalArgumentException on a missing, repeated, unknown or malformed argument */
        public static Args parse(String[] args) {
            Map<String, String> values = JobArgs.pairs(args, KEYS);
            return new Args(
                    SpanishDay.parse(values.get("--date")),
                    CatalogType.parse(values.get("--catalog")),
                    JobArgs.required(values, "--warehouse"));
        }
    }

    private SilverToGoldJob() {}

    public static void main(String[] args) {
        Args jobArgs = Args.parse(args);
        SparkSession spark = SparkSessions.forCatalog(jobArgs.catalog(), jobArgs.warehouse());
        try {
            run(spark, jobArgs);
        } finally {
            spark.stop();
        }
    }

    /**
     * Runs the job on a session already configured for the catalog (see {@link SparkSessions}).
     *
     * @throws IllegalArgumentException on invalid arguments, before reading silver
     * @throws MissingSilverDataException if silver has no rows for the day
     */
    public static void run(SparkSession spark, String[] args) {
        run(spark, Args.parse(args));
    }

    static void run(SparkSession spark, Args args) {
        Instant loadedAt = Instant.now();
        SpanishDay day = args.day();
        long silverSnapshot = pinSilverSnapshot(spark, day);
        // VERSION AS OF pins the read: if silver is reloaded while this job runs, gold and its audit row still
        // describe the same silver load. Docs: https://iceberg.apache.org/docs/latest/spark-queries/#time-travel
        Dataset<Row> silverDay = spark.sql("SELECT * FROM %s VERSION AS OF %d WHERE local_date = DATE '%s'"
                .formatted(SilverDemandWriter.TABLE, silverSnapshot, day));
        Dataset<Row> fact = GoldDemandTransform.factHourly(silverDay, day).cache();
        try {
            long rows = requireRows(fact, day);
            GoldDemandWriter.mergeDimSeries(spark, GoldDemandTransform.dimSeries(spark));
            GoldDemandWriter.mergeDimDate(spark, GoldDemandTransform.dimDate(spark, day));
            GoldDemandWriter.mergeFact(spark, fact, day);
            // After the merge the day in the fact is exactly these rows.
            LoadAudit.append(
                    spark,
                    new LoadAudit.Entry(
                            AUDIT_TABLE_NAME,
                            day,
                            loadedAt,
                            new LoadAudit.TableSnapshot(SOURCE_TABLE_NAME, silverSnapshot),
                            rows,
                            LoadAudit.latestSnapshotId(spark, GoldDemandWriter.FACT_DEMAND_HOURLY)));
        } finally {
            fact.unpersist();
        }
    }

    /**
     * The snapshot of the day's latest audited silver load, not silver's current snapshot: the current one may come
     * from loading another day, and its audit row would then point to that day's bronze file. Loads of other days
     * never touch this day's partition, so the data read is the same; the lineage is one exact hop.
     */
    private static long pinSilverSnapshot(SparkSession spark, SpanishDay day) {
        if (!spark.catalog().tableExists(SilverDemandWriter.TABLE)) {
            throw new MissingSilverDataException(
                    "No silver data for " + day + ": " + SilverDemandWriter.TABLE + " does not exist");
        }
        OptionalLong snapshot = LoadAudit.latestLoadSnapshotId(spark, SOURCE_TABLE_NAME, day);
        if (snapshot.isEmpty()) {
            throw new MissingSilverDataException("No silver load audited for " + day + " in " + LoadAudit.TABLE
                    + ": load the day into silver first (a silver load without its audit row is re-run)");
        }
        return snapshot.getAsLong();
    }

    /** One pass over the (cached) fact: the day must have rows, and every series must have a key. */
    private static long requireRows(Dataset<Row> fact, SpanishDay day) {
        Row stats = fact.agg(
                        count(lit(1)),
                        sum(when(col("series_key").isNull(), 1).otherwise(0)).cast("long"))
                .first();
        long rows = stats.getLong(0);
        if (rows == 0) {
            throw new MissingSilverDataException("No silver data for " + day + " in " + SilverDemandWriter.TABLE
                    + ": load the day into silver first");
        }
        // Silver only accepts known series, so this means dim_series and silver are out of sync: a code bug.
        if (stats.isNullAt(1) || stats.getLong(1) > 0) {
            throw new IllegalStateException("Silver has series without a key in "
                    + GoldDemandTransform.class.getSimpleName() + ".SERIES for " + day);
        }
        return rows;
    }
}
