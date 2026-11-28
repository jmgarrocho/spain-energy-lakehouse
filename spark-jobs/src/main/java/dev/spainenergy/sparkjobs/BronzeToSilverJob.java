package dev.spainenergy.sparkjobs;

import dev.spainenergy.domain.SpanishDay;
import java.time.Instant;
import org.apache.spark.SparkException;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;

/**
 * Bronze REE demand JSON for one Spanish day to {@code silver.ree_demand}. All or nothing: a missing dataset or
 * invalid data fails the job before any write. Re-running a day replaces its values, never duplicates them.
 * Each successful load appends one lineage row to {@link LoadAudit}.
 *
 * <p>Usage: {@code --date 2026-11-27 --bronze-root s3://<bucket> --catalog glue --warehouse s3://<bucket>}
 *
 * <p>On AWS, Iceberg's GlueCatalog puts new tables under the Glue database {@code locationUri} set by CDK
 * ({@code s3://<bucket>/silver/<table>}, {@code .../gold/<table>}) and only falls back to {@code <warehouse>/<db>.db}
 * without one (Iceberg 1.12.0 {@code GlueCatalog.defaultWarehouseLocation}; checked in #5). The Spark role can only
 * write {@code silver/} and {@code gold/}, so pass the bucket root as the warehouse.
 */
public final class BronzeToSilverJob {

    private BronzeToSilverJob() {}

    public static void main(String[] args) {
        JobArgs jobArgs = JobArgs.parse(args);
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
     * @throws IllegalArgumentException on invalid arguments, before reading bronze
     * @throws IncompleteBronzeDayException if a dataset is missing for the day
     * @throws InvalidBronzeDataException if the data fails validation
     */
    public static void run(SparkSession spark, String[] args) {
        run(spark, JobArgs.parse(args));
    }

    static void run(SparkSession spark, JobArgs args) {
        Instant loadedAt = Instant.now();
        SpanishDay day = args.day();
        BronzeDatasets.requireComplete(spark, args.bronzeRoot(), day);
        String path = BronzeDatasets.path(args.bronzeRoot(), BronzeDatasets.DEMAND, day);
        Dataset<Row> silver = null;
        try {
            Dataset<Row> bronze = ReeDemandReader.read(spark, path);
            // Cached so validation and the merge normally read the file once. cache() keeps the lineage: if blocks
            // are lost, Spark re-reads bronze. That is safe only because bronze for the day does not change while
            // the job runs (Step Functions runs ingestion before this job, never at the same time). A manual
            // re-run must not overlap an ingestion of the same day. The bronze hash is a separate read under
            // the same assumption.
            silver = SilverDemandTransform.toSilver(bronze).cache();
            validate(silver, day);
            String sha256 = LoadAudit.sha256(spark, path);
            SilverDemandWriter.merge(spark, silver, day);
            // After the merge the day in silver is exactly these rows.
            LoadAudit.append(
                    spark,
                    new LoadAudit.Entry(
                            "silver.ree_demand",
                            day,
                            loadedAt,
                            new LoadAudit.BronzeFile(path, sha256),
                            silver.count(),
                            LoadAudit.latestSnapshotId(spark, SilverDemandWriter.TABLE)));
        } finally {
            if (silver != null) {
                silver.unpersist();
            }
        }
    }

    /** Malformed JSON surfaces on the first read of the file, so it is reported here as bad data too. */
    private static void validate(Dataset<Row> silver, SpanishDay day) {
        try {
            SilverDemandTransform.validate(silver, day);
        } catch (InvalidBronzeDataException e) {
            throw e;
        } catch (Exception e) {
            // SparkException is checked but Scala throws it undeclared, so it can only be caught as Exception.
            // Anything else (S3 access, throttling) is not a data problem and keeps its own type.
            if (e instanceof SparkException) {
                throw new InvalidBronzeDataException("Cannot read bronze demand for " + day + ": " + e.getMessage(), e);
            }
            if (e instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException(e);
        }
    }
}
