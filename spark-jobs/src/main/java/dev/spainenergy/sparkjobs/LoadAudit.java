package dev.spainenergy.sparkjobs;

import static org.apache.spark.sql.functions.col;
import static org.apache.spark.sql.functions.sha2;

import dev.spainenergy.domain.SpanishDay;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.apache.spark.sql.RowFactory;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructType;

/**
 * Load control table {@code silver.load_audit}: one row per successful load of a day, append-only.
 * Lineage belongs to the load, not to each row (every row of a day comes from the same file and run), so it lives
 * here instead of being repeated in every silver row. It keeps every load, also after Iceberg snapshots expire.
 *
 * <p>Iceberg has no multi-table transactions: the row is appended after the silver commit. If the append fails, the
 * day is in silver without its audit row, and a re-run (idempotent) writes both again.
 */
public final class LoadAudit {

    public static final String TABLE = SparkSessions.CATALOG + ".silver.load_audit";

    static final StructType SCHEMA = new StructType()
            .add("table_name", DataTypes.StringType)
            .add("local_date", DataTypes.DateType)
            .add("loaded_at_utc", DataTypes.TimestampType)
            .add("bronze_path", DataTypes.StringType)
            .add("bronze_sha256", DataTypes.StringType)
            .add("rows_written", DataTypes.LongType)
            .add("snapshot_id", DataTypes.LongType);

    /** One load: which table and day, when, from which exact bronze bytes, and the Iceberg snapshot it created. */
    public record Entry(
            String tableName,
            SpanishDay day,
            Instant loadedAt,
            String bronzePath,
            String bronzeSha256,
            long rowsWritten,
            long snapshotId) {

        public Entry {
            Objects.requireNonNull(tableName, "tableName");
            Objects.requireNonNull(day, "day");
            Objects.requireNonNull(loadedAt, "loadedAt");
            Objects.requireNonNull(bronzePath, "bronzePath");
            Objects.requireNonNull(bronzeSha256, "bronzeSha256");
        }
    }

    private LoadAudit() {}

    /** Creates the table, not the namespace (see {@link SilverDemandWriter#createIfMissing}). */
    public static void createIfMissing(SparkSession spark) {
        spark.sql("""
                CREATE TABLE IF NOT EXISTS %s (
                    table_name    STRING    COMMENT 'Loaded table, e.g. silver.ree_demand',
                    local_date    DATE      COMMENT 'Loaded day in Europe/Madrid',
                    loaded_at_utc TIMESTAMP COMMENT 'Job start time, UTC',
                    bronze_path   STRING    COMMENT 'Bronze file read',
                    bronze_sha256 STRING    COMMENT 'SHA-256 of the bronze bytes read: identifies the file version',
                    rows_written  BIGINT    COMMENT 'Rows of the day in the table after the load',
                    snapshot_id   BIGINT    COMMENT 'Iceberg snapshot created by the load')
                USING iceberg
                PARTITIONED BY (table_name)
                TBLPROPERTIES ('format-version' = '2')
                """.formatted(TABLE));
    }

    public static void append(SparkSession spark, Entry entry) {
        createIfMissing(spark);
        var row = RowFactory.create(
                entry.tableName(),
                Date.valueOf(entry.day().date()),
                Timestamp.from(entry.loadedAt()),
                entry.bronzePath(),
                entry.bronzeSha256(),
                entry.rowsWritten(),
                entry.snapshotId());
        try {
            spark.createDataFrame(List.of(row), SCHEMA).writeTo(TABLE).append();
        } catch (Exception e) {
            // NoSuchTableException is checked but thrown undeclared by Scala; the table was just created.
            throw new IllegalStateException("Cannot append to " + TABLE, e);
        }
    }

    /** SHA-256 (hex) of a whole file, read as bytes by Spark so it works the same on disk and on S3. */
    public static String sha256(SparkSession spark, String path) {
        return spark.read()
                .format("binaryFile")
                .load(path)
                .select(sha2(col("content"), 256))
                .first()
                .getString(0);
    }

    /** Id of the table's latest snapshot, i.e. the commit just made by this job. */
    public static long latestSnapshotId(SparkSession spark, String table) {
        return spark.sql("SELECT snapshot_id FROM " + table + ".snapshots ORDER BY committed_at DESC LIMIT 1")
                .first()
                .getLong(0);
    }
}
