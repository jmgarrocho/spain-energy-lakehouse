package dev.spainenergy.sparkjobs;

import dev.spainenergy.domain.SpanishDay;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.spark.sql.SparkSession;

/**
 * Bronze layout written by the ingestion Lambda, and the check that a day is complete before silver reads it.
 * Ingestion writes datasets one at a time, so a failed run can leave a day with only some of them (decided in #3).
 */
public final class BronzeDatasets {

    /** REE national demand (real, scheduled, forecast) in 5-minute steps. */
    public static final String DEMAND = "demand-real-time";

    /**
     * Datasets every day must have. Mirrors {@code ReeDataset} in {@code ingestion}, which this Java 17 module
     * cannot depend on: adding a dataset there means adding its slug here.
     */
    public static final List<String> EXPECTED = List.of(BronzeDatasets.DEMAND);

    private BronzeDatasets() {}

    /** Same key as {@code BronzeKey} in {@code ingestion}, under {@code bronzeRoot}. */
    public static String path(String bronzeRoot, String dataset, SpanishDay day) {
        String root = bronzeRoot.endsWith("/") ? bronzeRoot.substring(0, bronzeRoot.length() - 1) : bronzeRoot;
        return "%s/bronze/ree/%s/date=%s/%s.json".formatted(root, dataset, day, dataset);
    }

    /** @throws IncompleteBronzeDayException if any expected dataset is missing for the day */
    public static void requireComplete(SparkSession spark, String bronzeRoot, SpanishDay day) {
        List<String> missing = new ArrayList<>();
        for (String dataset : EXPECTED) {
            if (!exists(spark, path(bronzeRoot, dataset, day))) {
                missing.add(dataset);
            }
        }
        if (!missing.isEmpty()) {
            throw new IncompleteBronzeDayException("Bronze day " + day + " is incomplete, missing datasets " + missing
                    + " under " + bronzeRoot + "; re-run ingestion for that day");
        }
    }

    private static boolean exists(SparkSession spark, String location) {
        Path path = new Path(location);
        try {
            FileSystem fs = path.getFileSystem(spark.sparkContext().hadoopConfiguration());
            return fs.isFile(path);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot check " + location, e);
        }
    }
}
