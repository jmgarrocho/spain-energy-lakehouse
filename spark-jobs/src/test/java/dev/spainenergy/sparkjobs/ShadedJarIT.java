package dev.spainenergy.sparkjobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Story #10, criterion 1: {@code mvn -B package} builds a shaded {@code spark-jobs-<version>-all.jar} that EMR
 * Serverless can run: the job classes, {@code domain}, Iceberg 1.12.0 and {@code iceberg-aws-bundle}, but not Spark
 * (provided by EMR).
 *
 * <p>An integration test ({@code *IT}): Failsafe runs it in {@code integration-test}, after {@code package}, so
 * {@code mvn -B verify} checks the real jar. Surefire never sees it (the jar does not exist yet in {@code test}).
 * Failsafe runs in the module directory, so the jar is under {@code target/}.
 */
class ShadedJarIT {

    private static JarFile jar;

    @BeforeAll
    static void openJar() throws IOException {
        List<Path> found = new ArrayList<>();
        try (DirectoryStream<Path> jars = Files.newDirectoryStream(Path.of("target"), "spark-jobs-*-all.jar")) {
            jars.forEach(found::add);
        }
        assertEquals(1, found.size(), "expected exactly one target/spark-jobs-<version>-all.jar, found " + found);
        String version = System.getProperty("project.version");
        if (version != null && !version.isBlank()) {
            assertEquals(
                    "spark-jobs-" + version + "-all.jar",
                    found.get(0).getFileName().toString());
        }
        jar = new JarFile(found.get(0).toFile());
    }

    private static boolean has(String entry) {
        return jar.getEntry(entry) != null;
    }

    @Test
    void shadedJarContainsTheJobClasses() {
        assertTrue(has("dev/spainenergy/sparkjobs/BronzeToSilverJob.class"), "BronzeToSilverJob missing");
        assertTrue(has("dev/spainenergy/sparkjobs/SilverToGoldJob.class"), "SilverToGoldJob missing");
    }

    @Test
    void shadedJarContainsTheDomainModule() {
        assertTrue(has("dev/spainenergy/domain/Megawatts.class"), "domain (Megawatts) missing");
        assertTrue(has("dev/spainenergy/domain/SpanishDay.class"), "domain (SpanishDay) missing");
    }

    @Test
    void shadedJarContainsIcebergSparkRuntime1120() throws IOException {
        assertTrue(has("org/apache/iceberg/spark/SparkCatalog.class"), "iceberg-spark-runtime missing");
        assertTrue(has("org/apache/iceberg/aws/glue/GlueCatalog.class"), "Iceberg Glue catalog missing");

        // Iceberg's own build metadata (read by IcebergBuild.version()).
        ZipEntry build = jar.getEntry("iceberg-build.properties");
        assertNotNull(build, "iceberg-build.properties missing: Iceberg is not shaded in");
        Properties p = new Properties();
        try (InputStream in = jar.getInputStream(build)) {
            p.load(in);
        }
        assertEquals("1.12.0", p.getProperty("git.build.version"), "Iceberg version in the jar");
    }

    @Test
    void shadedJarContainsIcebergAwsBundle() {
        // The AWS SDK v2 clients Iceberg's GlueCatalog and S3FileIO use, from iceberg-aws-bundle.
        assertTrue(has("software/amazon/awssdk/services/glue/GlueClient.class"), "Glue client missing");
        assertTrue(has("software/amazon/awssdk/services/s3/S3Client.class"), "S3 client missing");
    }

    @Test
    void shadedJarDoesNotContainSpark() {
        // Spark is provided by EMR; Iceberg's own org/apache/spark/sql/catalyst extensions are expected.
        assertFalse(has("org/apache/spark/sql/SparkSession.class"), "spark-sql must not be shaded in (provided)");
        assertFalse(has("org/apache/spark/SparkContext.class"), "spark-core must not be shaded in (provided)");
        assertFalse(has("scala/Predef.class"), "Scala comes with EMR's Spark and must not be shaded in");
    }

    @Test
    void shadedJarHasNoSignatureFilesThatWouldBreakLoading() {
        // Shading signed jars keeps their META-INF/*.SF, and the JVM then rejects the merged jar.
        jar.stream()
                .map(ZipEntry::getName)
                .filter(n -> n.startsWith("META-INF/") && n.indexOf('/', "META-INF/".length()) < 0)
                .forEach(n -> assertFalse(
                        n.endsWith(".SF") || n.endsWith(".DSA") || n.endsWith(".RSA"), "signature file " + n));
    }
}
