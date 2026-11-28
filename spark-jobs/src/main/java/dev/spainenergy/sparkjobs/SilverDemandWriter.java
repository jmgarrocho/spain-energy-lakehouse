package dev.spainenergy.sparkjobs;

import dev.spainenergy.domain.SpanishDay;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;

/**
 * Writes one validated day into {@code silver.ree_demand}. {@code MERGE INTO} on the grain keys makes re-runs
 * idempotent and exact (rows that vanished from bronze are deleted), and an Iceberg commit is atomic, so a failed write leaves the table as it was.
 * Docs: https://iceberg.apache.org/docs/latest/spark-writes/#merge-into
 */
public final class SilverDemandWriter {

    public static final String TABLE = SparkSessions.CATALOG + ".silver.ree_demand";

    private SilverDemandWriter() {}

    /**
     * Creates the table, not the {@code silver} namespace: on AWS the Glue database belongs to CDK (#5) and the
     * job's role cannot create it, so a missing database fails the job. The local Hadoop catalog needs none.
     */
    public static void createIfMissing(SparkSession spark) {
        spark.sql("""
                CREATE TABLE IF NOT EXISTS %s (
                    series             STRING    COMMENT 'real, scheduled, forecasted, total_scheduled',
                    interval_start_utc TIMESTAMP COMMENT 'Start of the 5-minute interval, UTC',
                    local_date         DATE      COMMENT 'Day in Europe/Madrid',
                    local_hour         INT       COMMENT 'Hour 0-23 in Europe/Madrid; repeated on the October DST day',
                    demand_mw          DOUBLE    COMMENT 'Demand for the interval as published by REE, MW',
                    source_last_update_utc TIMESTAMP COMMENT 'When REE last updated the series, UTC')
                USING iceberg
                PARTITIONED BY (local_date)
                TBLPROPERTIES ('format-version' = '2')
                """.formatted(TABLE));
    }

    public static void merge(SparkSession spark, Dataset<Row> silver, SpanishDay day) {
        createIfMissing(spark);
        String view = "silver_ree_demand_" + day.toString().replace('-', '_');
        silver.createOrReplaceTempView(view);
        // The local_date predicate limits the scan to the day's partition. Rows of that day that are no longer
        // in bronze are deleted, so after a re-run the day in silver is exactly the latest bronze file.
        spark.sql("""
                MERGE INTO %s t
                USING %s s
                ON t.local_date = DATE '%s' AND t.series = s.series AND t.interval_start_utc = s.interval_start_utc
                WHEN MATCHED THEN UPDATE SET *
                WHEN NOT MATCHED THEN INSERT *
                WHEN NOT MATCHED BY SOURCE AND t.local_date = DATE '%s' THEN DELETE
                """.formatted(TABLE, view, day, day));
        spark.catalog().dropTempView(view);
    }
}
