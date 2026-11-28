package dev.spainenergy.sparkjobs;

import static org.apache.spark.sql.functions.col;
import static org.apache.spark.sql.functions.collect_set;
import static org.apache.spark.sql.functions.count;
import static org.apache.spark.sql.functions.countDistinct;
import static org.apache.spark.sql.functions.from_utc_timestamp;
import static org.apache.spark.sql.functions.hour;
import static org.apache.spark.sql.functions.lit;
import static org.apache.spark.sql.functions.sum;
import static org.apache.spark.sql.functions.to_date;
import static org.apache.spark.sql.functions.to_timestamp;
import static org.apache.spark.sql.functions.when;

import dev.spainenergy.domain.SpanishDay;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.apache.spark.sql.Column;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;

/**
 * Bronze rows to the silver schema, at the source grain: one row per series and 5-minute interval.
 * Timestamps become UTC instants; Spain local date and hour are extra columns, so DST days (23 or 25 hours)
 * need no special case. {@link #validate} fails the job before anything is written.
 */
public final class SilverDemandTransform {

    /** REE sends ISO-8601 local times with offset, e.g. {@code 2026-10-25T02:00:00.000+01:00}. */
    static final String REE_DATETIME = "yyyy-MM-dd'T'HH:mm:ss.SSSXXX";

    private static final String MADRID = SpanishDay.ZONE.getId();

    /** REE series type → silver slug. A type not listed here fails the job instead of creating a new series. */
    public static final Map<String, String> SERIES = Map.of(
            "Real", "real",
            "Scheduled", "scheduled",
            "Forecasted", "forecasted",
            "Total scheduled", "total_scheduled");

    private static final int INTERVAL_SECONDS = 5 * 60;

    private SilverDemandTransform() {}

    /** Columns: series, interval_start_utc, local_date, local_hour, demand_mw, source_last_update_utc. */
    public static Dataset<Row> toSilver(Dataset<Row> bronze) {
        Column start = to_timestamp(col("datetime"), REE_DATETIME);
        // The session time zone is UTC, so from_utc_timestamp gives Madrid wall-clock time.
        Column local = from_utc_timestamp(start, MADRID);
        return bronze.select(
                series(col("series_type")).as("series"),
                start.as("interval_start_utc"),
                to_date(local).as("local_date"),
                hour(local).as("local_hour"),
                col("value").as("demand_mw"),
                to_timestamp(col("last_update"), REE_DATETIME).as("source_last_update_utc"));
    }

    /** Null for an unknown type, which {@link #validate} reports. */
    private static Column series(Column type) {
        Column slug = lit(null).cast("string");
        for (Map.Entry<String, String> e : SERIES.entrySet()) {
            slug = when(type.equalTo(e.getKey()), e.getValue()).otherwise(slug);
        }
        return slug;
    }

    /**
     * Checks the whole day in one pass: rows exist, every series is known and all of them are present (a missing
     * series would otherwise be deleted from silver by the merge), keys are complete and unique, every
     * interval is on the 5-minute grid inside the day's UTC bounds, every demand is a non-negative number and
     * every row has REE's last-update time. Parsing failures show up here as nulls (Spark's ANSI mode is off).
     *
     * @throws InvalidBronzeDataException listing every problem found
     */
    public static void validate(Dataset<Row> silver, SpanishDay day) {
        Column series = col("series");
        Column start = col("interval_start_utc");
        Column demand = col("demand_mw");
        Row stats = silver.agg(
                        count(lit(1)),
                        countDistinct(series, start),
                        flagged(series.isNull().or(start.isNull())),
                        flagged(series.isNull()),
                        flagged(start.isNull()),
                        flagged(start.lt(lit(Timestamp.from(day.startUtc())))
                                .or(start.geq(lit(Timestamp.from(day.endUtc()))))),
                        flagged(start.cast("long").mod(INTERVAL_SECONDS).notEqual(0)),
                        flagged(demand.isNull().or(demand.isNaN())),
                        flagged(demand.lt(0)),
                        flagged(col("source_last_update_utc").isNull()),
                        collect_set(series))
                .first();
        long rows = stats.getLong(0);
        if (rows == 0) {
            throw new InvalidBronzeDataException("No demand values for " + day + ": not an REE demand response");
        }
        List<String> problems = new ArrayList<>();
        // countDistinct skips rows with a null key, so those are not counted as duplicates.
        addIf(problems, rows - stats.getLong(1) - stats.getLong(2), "duplicate (series, interval) rows");
        addIf(problems, stats.getLong(3), "rows with an unknown series (expected " + SERIES.keySet() + ")");
        addIf(problems, stats.getLong(4), "rows without a valid datetime");
        addIf(
                problems,
                stats.getLong(5),
                "intervals outside " + day + " (" + day.startUtc() + " to " + day.endUtc() + ")");
        addIf(problems, stats.getLong(6), "intervals not on the 5-minute grid");
        addIf(problems, stats.getLong(7), "null demand values");
        addIf(problems, stats.getLong(8), "negative demand values");
        addIf(problems, stats.getLong(9), "rows without a valid last-update time");
        TreeSet<String> missing = new TreeSet<>(SERIES.values());
        missing.removeAll(stats.<String>getList(10));
        if (!missing.isEmpty()) {
            problems.add("missing series " + missing);
        }
        if (!problems.isEmpty()) {
            throw new InvalidBronzeDataException("Invalid bronze data for " + day + ": " + String.join(", ", problems));
        }
    }

    private static Column flagged(Column condition) {
        return sum(when(condition, 1).otherwise(0)).cast("long");
    }

    private static void addIf(List<String> problems, long n, String what) {
        if (n > 0) {
            problems.add(n + " " + what);
        }
    }
}
