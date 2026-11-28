package dev.spainenergy.sparkjobs;

import java.util.Objects;
import org.apache.spark.sql.SparkSession;

/**
 * Builds Spark sessions with Iceberg. Every job uses one Iceberg catalog named {@value #CATALOG}, so table names
 * are the same locally and on AWS: only the catalog behind the name changes.
 * Docs: https://iceberg.apache.org/docs/latest/spark-configuration/
 */
public final class SparkSessions {

    public static final String CATALOG = "lake";

    private SparkSessions() {}

    /** Local session ({@code local[2]}) with a Hadoop catalog in {@code warehouse}: tests and local spikes. */
    public static SparkSession local(String warehouse) {
        return configure(SparkSession.builder().master("local[2]"), CatalogType.HADOOP, warehouse)
                .config("spark.ui.enabled", "false")
                .config("spark.sql.shuffle.partitions", "2")
                .getOrCreate();
    }

    /** Session for {@code spark-submit}: the master comes from the cluster. */
    public static SparkSession forCatalog(CatalogType catalog, String warehouse) {
        return configure(SparkSession.builder(), catalog, warehouse).getOrCreate();
    }

    static SparkSession.Builder configure(SparkSession.Builder builder, CatalogType catalog, String warehouse) {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(warehouse, "warehouse");
        String prefix = "spark.sql.catalog." + CATALOG;
        builder.appName("spain-energy-lakehouse")
                .config("spark.sql.extensions", "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions")
                // All timestamps are UTC; Spain local time is derived explicitly where needed.
                .config("spark.sql.session.timeZone", "UTC")
                .config(prefix, "org.apache.iceberg.spark.SparkCatalog")
                .config(prefix + ".warehouse", warehouse);
        return switch (catalog) {
            case HADOOP -> builder.config(prefix + ".type", "hadoop");
            case GLUE ->
                builder.config(prefix + ".catalog-impl", "org.apache.iceberg.aws.glue.GlueCatalog")
                        .config(prefix + ".io-impl", "org.apache.iceberg.aws.s3.S3FileIO");
        };
    }
}
