package dev.spainenergy.sparkjobs;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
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
        builder.appName("spain-energy-lakehouse");
        catalogProperties(catalog, warehouse, System.getenv()).forEach(builder::config);
        return builder;
    }

    /**
     * Every {@code spark.sql.*} setting for {@code catalog}. For GLUE, optional endpoint overrides are read from
     * {@code environment} ({@link #GLUE_OVERRIDES}); they are absent in AWS and exist so a local emulator (Floci,
     * #38) can stand in for Glue and S3. Blank values count as absent; HADOOP ignores them.
     *
     * @throws IllegalArgumentException for GLUE when only one of {@code LAKE_GLUE_ENDPOINT} and
     *     {@code LAKE_S3_ENDPOINT} is set The same keys can be
     * passed as {@code --conf spark.sql.catalog.lake.<key>=...} instead.
     */
    public static Map<String, String> catalogProperties(
            CatalogType catalog, String warehouse, Map<String, String> environment) {
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(warehouse, "warehouse");
        Objects.requireNonNull(environment, "environment");
        String prefix = "spark.sql.catalog." + CATALOG;
        Map<String, String> props = new LinkedHashMap<>();
        props.put("spark.sql.extensions", "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions");
        // All timestamps are UTC; Spain local time is derived explicitly where needed.
        props.put("spark.sql.session.timeZone", "UTC");
        props.put(prefix, "org.apache.iceberg.spark.SparkCatalog");
        props.put(prefix + ".warehouse", warehouse);
        switch (catalog) {
            case HADOOP -> props.put(prefix + ".type", "hadoop");
            case GLUE -> {
                props.put(prefix + ".catalog-impl", "org.apache.iceberg.aws.glue.GlueCatalog");
                props.put(prefix + ".io-impl", "org.apache.iceberg.aws.s3.S3FileIO");
                requireBothEndpointsOrNone(environment);
                GLUE_OVERRIDES.forEach((variable, key) -> {
                    String value = environment.get(variable);
                    if (isSet(value)) {
                        props.put(prefix + "." + key, value.strip());
                    }
                });
            }
        }
        return props;
    }

    /**
     * Glue and S3 must go to the same place: with only one endpoint set, Iceberg would write data to the emulator
     * and register tables in the real Glue (or the reverse) with the default credentials. Decided in #38.
     */
    private static void requireBothEndpointsOrNone(Map<String, String> environment) {
        boolean glue = isSet(environment.get("LAKE_GLUE_ENDPOINT"));
        boolean s3 = isSet(environment.get("LAKE_S3_ENDPOINT"));
        if (glue != s3) {
            throw new IllegalArgumentException("Set both LAKE_GLUE_ENDPOINT and LAKE_S3_ENDPOINT or neither; only "
                    + (glue ? "LAKE_GLUE_ENDPOINT" : "LAKE_S3_ENDPOINT") + " is set");
        }
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Environment variable -> Iceberg AWS property (names checked in the Iceberg 1.12.0 {@code AwsProperties},
     * {@code AwsClientProperties} and {@code S3FileIOProperties} constants). A {@code LAKE_} prefix, not the SDK's
     * own {@code AWS_ENDPOINT_URL_*}, so an override is never switched on by accident.
     */
    static final Map<String, String> GLUE_OVERRIDES = orderedMap(
            "LAKE_GLUE_ENDPOINT", "glue.endpoint",
            "LAKE_S3_ENDPOINT", "s3.endpoint",
            "LAKE_S3_PATH_STYLE_ACCESS", "s3.path-style-access",
            "LAKE_CLIENT_REGION", "client.region",
            "LAKE_ACCESS_KEY_ID", "s3.access-key-id",
            "LAKE_SECRET_ACCESS_KEY", "s3.secret-access-key");

    private static Map<String, String> orderedMap(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return Collections.unmodifiableMap(map);
    }
}
