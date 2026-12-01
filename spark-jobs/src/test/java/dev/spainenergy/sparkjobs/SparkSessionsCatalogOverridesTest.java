package dev.spainenergy.sparkjobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Criterion 4 of #38 (Floci spike), the part that runs in {@code mvn -B verify}: optional endpoint overrides for
 * the GLUE catalog, absent by default. The run against Floci (twice for 2026-10-25, 1200 rows) is manual.
 * No SparkSession is started: the test checks the catalog properties the session would be built with.
 *
 * <p>API under test: {@link SparkSessions#catalogProperties(CatalogType, String, Map)}, which {@code configure}
 * applies as is ({@code System.getenv()} in production). Environment variable -> Iceberg property under
 * {@code spark.sql.catalog.lake.}:
 * <pre>
 *   LAKE_GLUE_ENDPOINT        -> glue.endpoint
 *   LAKE_S3_ENDPOINT          -> s3.endpoint
 *   LAKE_S3_PATH_STYLE_ACCESS -> s3.path-style-access
 *   LAKE_CLIENT_REGION        -> client.region
 *   LAKE_ACCESS_KEY_ID        -> s3.access-key-id
 *   LAKE_SECRET_ACCESS_KEY    -> s3.secret-access-key
 * </pre>
 * The Spark conf route needs no code: {@code --conf spark.sql.catalog.lake.glue.endpoint=...} uses the same keys.
 */
class SparkSessionsCatalogOverridesTest {

    private static final String WAREHOUSE = "s3://lake-bucket/warehouse";
    private static final String PREFIX = "spark.sql.catalog." + SparkSessions.CATALOG + ".";

    private static final Map<String, String> ENV_TO_PROPERTY = Map.of(
            "LAKE_GLUE_ENDPOINT", PREFIX + "glue.endpoint",
            "LAKE_S3_ENDPOINT", PREFIX + "s3.endpoint",
            "LAKE_S3_PATH_STYLE_ACCESS", PREFIX + "s3.path-style-access",
            "LAKE_CLIENT_REGION", PREFIX + "client.region",
            "LAKE_ACCESS_KEY_ID", PREFIX + "s3.access-key-id",
            "LAKE_SECRET_ACCESS_KEY", PREFIX + "s3.secret-access-key");

    private static final Set<String> ENDPOINTS = Set.of("LAKE_GLUE_ENDPOINT", "LAKE_S3_ENDPOINT");

    private static Map<String, String> flociEnvironment() {
        Map<String, String> env = new HashMap<>();
        env.put("LAKE_GLUE_ENDPOINT", "http://localhost:4566");
        env.put("LAKE_S3_ENDPOINT", "http://localhost:4566");
        env.put("LAKE_S3_PATH_STYLE_ACCESS", "true");
        env.put("LAKE_CLIENT_REGION", "eu-south-2");
        env.put("LAKE_ACCESS_KEY_ID", "test");
        env.put("LAKE_SECRET_ACCESS_KEY", "test");
        return env;
    }

    @Test
    void glueSessionConfigIsUnchangedWithoutOverrides() {
        // The exact configuration the jobs had on AWS before #38: nothing added, nothing dropped.
        Map<String, String> expected = Map.of(
                "spark.sql.extensions",
                "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions",
                "spark.sql.session.timeZone",
                "UTC",
                "spark.sql.catalog.lake",
                "org.apache.iceberg.spark.SparkCatalog",
                PREFIX + "warehouse",
                WAREHOUSE,
                PREFIX + "catalog-impl",
                "org.apache.iceberg.aws.glue.GlueCatalog",
                PREFIX + "io-impl",
                "org.apache.iceberg.aws.s3.S3FileIO");

        assertEquals(expected, SparkSessions.catalogProperties(CatalogType.GLUE, WAREHOUSE, Map.of()));
    }

    @Test
    void hadoopSessionConfigIsUnchanged() {
        Map<String, String> expected = Map.of(
                "spark.sql.extensions",
                "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions",
                "spark.sql.session.timeZone",
                "UTC",
                "spark.sql.catalog.lake",
                "org.apache.iceberg.spark.SparkCatalog",
                PREFIX + "warehouse",
                "/tmp/warehouse",
                PREFIX + "type",
                "hadoop");

        assertEquals(expected, SparkSessions.catalogProperties(CatalogType.HADOOP, "/tmp/warehouse", Map.of()));
    }

    @Test
    void unrelatedEnvironmentVariablesDoNotChangeGlueConfig() {
        Map<String, String> env = Map.of(
                "AWS_ENDPOINT_URL", "http://localhost:4566",
                "AWS_REGION", "eu-south-2",
                "HOME", "/home/user");

        assertEquals(
                SparkSessions.catalogProperties(CatalogType.GLUE, WAREHOUSE, Map.of()),
                SparkSessions.catalogProperties(CatalogType.GLUE, WAREHOUSE, env));
    }

    @Test
    void glueOverridesSetEndpointsPathStyleRegionAndStaticCredentials() {
        Map<String, String> props = SparkSessions.catalogProperties(CatalogType.GLUE, WAREHOUSE, flociEnvironment());

        assertEquals("http://localhost:4566", props.get(PREFIX + "glue.endpoint"));
        assertEquals("http://localhost:4566", props.get(PREFIX + "s3.endpoint"));
        assertEquals("true", props.get(PREFIX + "s3.path-style-access"));
        assertEquals("eu-south-2", props.get(PREFIX + "client.region"));
        assertEquals("test", props.get(PREFIX + "s3.access-key-id"));
        assertEquals("test", props.get(PREFIX + "s3.secret-access-key"));
    }

    @Test
    void glueOverridesOnlyAddKeysAndNeverChangeTheDefaultOnes() {
        Map<String, String> base = SparkSessions.catalogProperties(CatalogType.GLUE, WAREHOUSE, Map.of());
        Map<String, String> withOverrides =
                SparkSessions.catalogProperties(CatalogType.GLUE, WAREHOUSE, flociEnvironment());

        Map<String, String> withoutOverrideKeys = new HashMap<>(withOverrides);
        withoutOverrideKeys.keySet().removeAll(ENV_TO_PROPERTY.values());
        assertEquals(base, withoutOverrideKeys);
    }

    @Test
    void eachOtherGlueOverrideIsIndependent() {
        for (Map.Entry<String, String> entry : ENV_TO_PROPERTY.entrySet()) {
            if (ENDPOINTS.contains(entry.getKey())) {
                continue;
            }
            Map<String, String> env = Map.of(entry.getKey(), "value-" + entry.getKey());

            Map<String, String> props = SparkSessions.catalogProperties(CatalogType.GLUE, WAREHOUSE, env);

            assertEquals("value-" + entry.getKey(), props.get(entry.getValue()), entry.getKey());
            for (String other : ENV_TO_PROPERTY.values()) {
                if (!other.equals(entry.getValue())) {
                    assertFalse(props.containsKey(other), entry.getKey() + " must not set " + other);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"LAKE_GLUE_ENDPOINT", "LAKE_S3_ENDPOINT"})
    void oneEndpointWithoutTheOtherFails(String onlyOne) {
        // Otherwise data and table metadata would go to different backends (one of them the real account).
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class,
                () -> SparkSessions.catalogProperties(
                        CatalogType.GLUE, WAREHOUSE, Map.of(onlyOne, "http://localhost:4566")));

        assertTrue(e.getMessage().contains(onlyOne), e.getMessage());
    }

    @Test
    void blankEndpointCountsAsUnsetForTheBothOrNoneRule() {
        Map<String, String> env = Map.of("LAKE_GLUE_ENDPOINT", "http://localhost:4566", "LAKE_S3_ENDPOINT", " ");

        assertThrows(
                IllegalArgumentException.class,
                () -> SparkSessions.catalogProperties(CatalogType.GLUE, WAREHOUSE, env));
    }

    @Test
    void bothEndpointsTogetherAreAccepted() {
        Map<String, String> props = SparkSessions.catalogProperties(
                CatalogType.GLUE,
                WAREHOUSE,
                Map.of("LAKE_GLUE_ENDPOINT", "http://localhost:4566", "LAKE_S3_ENDPOINT", "http://localhost:4566"));

        assertEquals("http://localhost:4566", props.get(PREFIX + "glue.endpoint"));
        assertEquals("http://localhost:4566", props.get(PREFIX + "s3.endpoint"));
    }

    @Test
    void blankOverrideIsTreatedAsAbsent() {
        Map<String, String> env = new HashMap<>();
        for (String name : ENV_TO_PROPERTY.keySet()) {
            env.put(name, List.of("", "  ").get(name.length() % 2));
        }

        assertEquals(
                SparkSessions.catalogProperties(CatalogType.GLUE, WAREHOUSE, Map.of()),
                SparkSessions.catalogProperties(CatalogType.GLUE, WAREHOUSE, env));
    }

    @Test
    void hadoopCatalogIgnoresGlueOverrides() {
        String localWarehouse = "/tmp/warehouse";

        assertEquals(
                SparkSessions.catalogProperties(CatalogType.HADOOP, localWarehouse, Map.of()),
                SparkSessions.catalogProperties(CatalogType.HADOOP, localWarehouse, flociEnvironment()));
    }
}
