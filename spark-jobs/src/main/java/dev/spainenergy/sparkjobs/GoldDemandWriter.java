package dev.spainenergy.sparkjobs;

import dev.spainenergy.domain.SpanishDay;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;

/**
 * Writes the gold star schema. Every table is written with {@code MERGE INTO} on its keys, so re-runs never
 * duplicate rows; each Iceberg commit is atomic per table. Like silver, the tables are created here but the
 * {@code gold} namespace is not: on AWS the Glue database belongs to CDK (#5).
 * Docs: https://iceberg.apache.org/docs/latest/spark-writes/#merge-into
 */
public final class GoldDemandWriter {

    public static final String DIM_DATE = SparkSessions.CATALOG + ".gold.dim_date";
    public static final String DIM_SERIES = SparkSessions.CATALOG + ".gold.dim_series";
    public static final String FACT_DEMAND_HOURLY = SparkSessions.CATALOG + ".gold.fact_demand_hourly";

    private GoldDemandWriter() {}

    public static void createIfMissing(SparkSession spark) {
        spark.sql("""
                CREATE TABLE IF NOT EXISTS %s (
                    date_key      INT     COMMENT 'YYYYMMDD of the Spanish day',
                    calendar_date DATE    COMMENT 'Day in Europe/Madrid',
                    year          INT,
                    quarter       INT,
                    month         INT,
                    day_of_month  INT,
                    day_of_week   INT     COMMENT 'ISO: 1 = Monday, 7 = Sunday',
                    is_weekend    BOOLEAN,
                    hours_in_day  INT     COMMENT '23 (last Sunday of March), 24, or 25 (last Sunday of October)')
                USING iceberg
                TBLPROPERTIES ('format-version' = '2')
                """.formatted(DIM_DATE));
        spark.sql("""
                CREATE TABLE IF NOT EXISTS %s (
                    series_key  INT     COMMENT 'Fixed key 1-4',
                    series_code STRING  COMMENT 'real, scheduled, forecasted, total_scheduled (as in silver)',
                    series_name STRING,
                    is_actual   BOOLEAN COMMENT 'True for measured demand, false for plans and forecasts')
                USING iceberg
                TBLPROPERTIES ('format-version' = '2')
                """.formatted(DIM_SERIES));
        spark.sql("""
                CREATE TABLE IF NOT EXISTS %s (
                    hour_start_utc     TIMESTAMP COMMENT 'Start of the UTC hour; with series_key, the key',
                    series_key         INT       COMMENT 'FK to dim_series',
                    date_key           INT       COMMENT 'FK to dim_date: the Spanish day of the hour',
                    local_hour         INT       COMMENT 'Hour 0-23 in Europe/Madrid; 2 appears twice on the October DST day',
                    utc_offset_minutes INT       COMMENT 'Europe/Madrid offset for the hour: 60 (CET) or 120 (CEST)',
                    avg_demand_mw      DOUBLE    COMMENT 'Mean of the 5-minute values in the hour, MW',
                    min_demand_mw      DOUBLE    COMMENT 'Lowest 5-minute value of the hour, MW',
                    max_demand_mw      DOUBLE    COMMENT 'Highest 5-minute value of the hour, MW',
                    interval_count     INT       COMMENT '5-minute values in the hour: 12 when complete')
                USING iceberg
                PARTITIONED BY (date_key)
                TBLPROPERTIES ('format-version' = '2')
                """.formatted(FACT_DEMAND_HOURLY));
    }

    /** Upserts the static series list. Series are never deleted: facts of past days may reference them. */
    public static void mergeDimSeries(SparkSession spark, Dataset<Row> dimSeries) {
        merge(spark, dimSeries, "gold_dim_series", """
                MERGE INTO %s t
                USING %%s s
                ON t.series_key = s.series_key
                WHEN MATCHED THEN UPDATE SET *
                WHEN NOT MATCHED THEN INSERT *
                """.formatted(DIM_SERIES));
    }

    public static void mergeDimDate(SparkSession spark, Dataset<Row> dimDate) {
        merge(spark, dimDate, "gold_dim_date", """
                MERGE INTO %s t
                USING %%s s
                ON t.date_key = s.date_key
                WHEN MATCHED THEN UPDATE SET *
                WHEN NOT MATCHED THEN INSERT *
                """.formatted(DIM_DATE));
    }

    /**
     * Replaces the day in the fact with {@code fact}. The {@code date_key} predicate limits the scan and the delete to
     * the day's partition: hours that vanished from silver are deleted, other days are never touched.
     */
    public static void mergeFact(SparkSession spark, Dataset<Row> fact, SpanishDay day) {
        int dateKey = GoldDemandTransform.dateKey(day);
        merge(spark, fact, "gold_fact_demand_hourly_" + dateKey, """
                MERGE INTO %s t
                USING %%s s
                ON t.date_key = %d AND t.hour_start_utc = s.hour_start_utc AND t.series_key = s.series_key
                WHEN MATCHED THEN UPDATE SET *
                WHEN NOT MATCHED THEN INSERT *
                WHEN NOT MATCHED BY SOURCE AND t.date_key = %d THEN DELETE
                """.formatted(FACT_DEMAND_HOURLY, dateKey, dateKey));
    }

    /** {@code sql} has one {@code %s} left for the source view. */
    private static void merge(SparkSession spark, Dataset<Row> source, String view, String sql) {
        createIfMissing(spark);
        source.createOrReplaceTempView(view);
        try {
            spark.sql(sql.formatted(view));
        } finally {
            spark.catalog().dropTempView(view);
        }
    }
}
