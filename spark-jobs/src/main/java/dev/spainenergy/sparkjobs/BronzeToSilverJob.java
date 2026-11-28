package dev.spainenergy.sparkjobs;

import dev.spainenergy.domain.SpanishDay;
import org.apache.spark.SparkException;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;

/**
 * Bronze REE demand JSON for one Spanish day to {@code silver.ree_demand}. All or nothing: a missing dataset or
 * invalid data fails the job before any write. Re-running a day replaces its values, never duplicates them.
 *
 * <p>Usage: {@code --date 2026-11-27 --bronze-root s3://bucket --catalog glue --warehouse s3://bucket/warehouse}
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
        SpanishDay day = args.day();
        BronzeDatasets.requireComplete(spark, args.bronzeRoot(), day);
        Dataset<Row> silver = null;
        try {
            Dataset<Row> bronze =
                    ReeDemandReader.read(spark, BronzeDatasets.path(args.bronzeRoot(), BronzeDatasets.DEMAND, day));
            // Cached so validation and the merge read the file once and see the same rows.
            silver = SilverDemandTransform.toSilver(bronze).cache();
            validate(silver, day);
            SilverDemandWriter.merge(spark, silver, day);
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
