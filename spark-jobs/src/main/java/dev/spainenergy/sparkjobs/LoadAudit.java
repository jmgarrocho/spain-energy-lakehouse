package dev.spainenergy.sparkjobs;

import static org.apache.spark.sql.functions.col;
import static org.apache.spark.sql.functions.sha2;

import dev.spainenergy.domain.SpanishDay;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import org.apache.iceberg.Snapshot;
import org.apache.iceberg.spark.Spark3Util;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.RowFactory;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.catalyst.analysis.NoSuchTableException;
import org.apache.spark.sql.catalyst.parser.ParseException;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructType;

/**
 * Load control table {@code silver.load_audit}: one row per successful load of a day, append-only, for every layer.
 * Lineage belongs to the load, not to each row (every row of a day comes from the same source and run), so it lives
 * here instead of being repeated in every row. It keeps every load, also after Iceberg snapshots expire.
 *
 * <p>A load reads either a bronze file (path + SHA-256 of its bytes) or an Iceberg table (name + the snapshot read).
 * Chaining {@code source_snapshot_id} to the {@code snapshot_id} of the source table's own audit row walks the
 * lineage back to bronze: gold → silver snapshot → bronze SHA-256.
 *
 * <p>It lives in the {@code silver} namespace to avoid a third Glue database: it is the lake's load log, not a
 * silver dataset.
 *
 * <p>Iceberg has no multi-table transactions: the row is appended after the data commit. If the append fails, the
 * day is loaded without its audit row, and a re-run (idempotent) writes both again.
 */
public final class LoadAudit {

    public static final String TABLE = SparkSessions.CATALOG + ".silver.load_audit";

    static final StructType SCHEMA = new StructType()
            .add("table_name", DataTypes.StringType)
            .add("local_date", DataTypes.DateType)
            .add("loaded_at_utc", DataTypes.TimestampType)
            .add("bronze_path", DataTypes.StringType)
            .add("bronze_sha256", DataTypes.StringType)
            .add("source_table", DataTypes.StringType)
            .add("source_snapshot_id", DataTypes.LongType)
            .add("rows_written", DataTypes.LongType)
            .add("snapshot_id", DataTypes.LongType);

    /** Where a load read from: exactly one bronze file or one Iceberg table snapshot. */
    public sealed interface Source {}

    /** A bronze file, identified by its SHA-256 because bronze keys are overwritten on re-ingestion. */
    public record BronzeFile(String path, String sha256) implements Source {
        public BronzeFile {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(sha256, "sha256");
        }
    }

    /** An Iceberg table read at a pinned snapshot. */
    public record TableSnapshot(String table, long snapshotId) implements Source {
        public TableSnapshot {
            Objects.requireNonNull(table, "table");
        }
    }

    /** One load: which table and day, when, from which exact source, and the Iceberg snapshot it created. */
    public record Entry(
            String tableName, SpanishDay day, Instant loadedAt, Source source, long rowsWritten, long snapshotId) {

        public Entry {
            Objects.requireNonNull(tableName, "tableName");
            Objects.requireNonNull(day, "day");
            Objects.requireNonNull(loadedAt, "loadedAt");
            Objects.requireNonNull(source, "source");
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
                    bronze_path   STRING    COMMENT 'Bronze file read; null when the source is a table',
                    bronze_sha256 STRING    COMMENT 'SHA-256 of the bronze bytes read; null when the source is a table',
                    source_table  STRING    COMMENT 'Iceberg table read, e.g. silver.ree_demand; null for bronze',
                    source_snapshot_id BIGINT COMMENT 'Snapshot of source_table read; null for bronze',
                    rows_written  BIGINT    COMMENT 'Rows of the day in the table after the load',
                    snapshot_id   BIGINT    COMMENT 'Iceberg snapshot created by the load')
                USING iceberg
                PARTITIONED BY (table_name)
                TBLPROPERTIES ('format-version' = '2')
                """.formatted(TABLE));
    }

    public static void append(SparkSession spark, Entry entry) {
        createIfMissing(spark);
        BronzeFile bronze = entry.source() instanceof BronzeFile b ? b : null;
        TableSnapshot table = entry.source() instanceof TableSnapshot t ? t : null;
        var row = RowFactory.create(
                entry.tableName(),
                Date.valueOf(entry.day().date()),
                Timestamp.from(entry.loadedAt()),
                bronze == null ? null : bronze.path(),
                bronze == null ? null : bronze.sha256(),
                table == null ? null : table.table(),
                table == null ? null : table.snapshotId(),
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

    /**
     * Snapshot created by the latest audited load of {@code tableName} (as written in {@code table_name}, e.g.
     * {@code silver.ree_demand}) for the day; empty if the day was never loaded or the audit table does not exist.
     */
    public static OptionalLong latestLoadSnapshotId(SparkSession spark, String tableName, SpanishDay day) {
        if (!spark.catalog().tableExists(TABLE)) {
            return OptionalLong.empty();
        }
        List<Row> rows = spark.table(TABLE)
                .where(col("table_name")
                        .equalTo(tableName)
                        .and(col("local_date").equalTo(Date.valueOf(day.date()))))
                .orderBy(col("loaded_at_utc").desc())
                .select("snapshot_id")
                .takeAsList(1);
        return rows.isEmpty()
                ? OptionalLong.empty()
                : OptionalLong.of(rows.get(0).getLong(0));
    }

    /** Id of the table's current snapshot: the commit just made by this job. */
    public static long latestSnapshotId(SparkSession spark, String table) {
        return currentSnapshotId(spark, table)
                .orElseThrow(() -> new IllegalStateException(table + " has no snapshot after a write"));
    }

    /**
     * Id of the table's current snapshot, empty if the table was never written. Read from the table metadata, not
     * from the {@code snapshots} metadata table, so a rollback cannot make an older snapshot look current.
     */
    public static OptionalLong currentSnapshotId(SparkSession spark, String table) {
        try {
            Snapshot current = Spark3Util.loadIcebergTable(spark, table).currentSnapshot();
            return current == null ? OptionalLong.empty() : OptionalLong.of(current.snapshotId());
        } catch (ParseException | NoSuchTableException e) {
            throw new IllegalStateException("Cannot load Iceberg table " + table, e);
        }
    }
}
