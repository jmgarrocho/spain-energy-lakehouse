package dev.spainenergy.infra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Story #10, criterion 2 (asset source): the Spark jar is passed in like the ingestion jar, through the optional
 * context {@code sparkJobsJar}, defaulting to the shaded jar of the current project version.
 */
class SparkJobsJarPathTest {

    @TempDir
    Path tempDir;

    @Test
    void contextKeyIsSparkJobsJar() {
        assertEquals("sparkJobsJar", LakehouseApp.SPARK_JOBS_JAR);
    }

    @Test
    void derivesTheShadedJarNameFromTheProjectVersion() {
        assertEquals(
                Path.of("..", "spark-jobs", "target", "spark-jobs-0.2.0-all.jar"),
                LakehouseApp.sparkJobsJar(null, "0.2.0"));
    }

    @Test
    void contextValueWins() {
        assertEquals(Path.of("/tmp/custom-all.jar"), LakehouseApp.sparkJobsJar("/tmp/custom-all.jar", "0.2.0"));
    }

    @Test
    void failsClearlyWithoutContextOrVersion() {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> LakehouseApp.sparkJobsJar(null, " "));
        assertTrue(e.getMessage().contains("sparkJobsJar"), e.getMessage());
    }

    @Test
    void synthesisFailsClearlyWhenTheSparkJarDoesNotExist() throws IOException {
        Path ingestionJar = InfraFixtures.dummyJar(tempDir);
        Path missing = tempDir.resolve("spark-jobs-0.2.0-all.jar");

        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class,
                () -> LakehouseApp.build(
                        InfraFixtures.appWithAlertEmail(),
                        ingestionJar,
                        missing,
                        InfraFixtures.dummyInsightsJar(tempDir)));
        assertTrue(
                e.getMessage().contains("sparkJobsJar") || e.getMessage().contains(missing.toString()),
                "the message must name the context key or the missing path: " + e.getMessage());
    }

    @Test
    void sparkJarAssetIsBuiltFromTheGivenJar() throws IOException {
        Path a = Files.createDirectories(tempDir.resolve("a"));
        Path b = Files.createDirectories(tempDir.resolve("b"));
        Path otherSparkJar = InfraFixtures.dummyJar(b); // different content from dummySparkJar

        Path insightsJar = InfraFixtures.dummyInsightsJar(a);

        String keyA = InfraFixtures.sparkJarKey(LakehouseApp.build(
                        InfraFixtures.appWithAlertEmail(),
                        InfraFixtures.dummyJar(a),
                        InfraFixtures.dummySparkJar(a),
                        insightsJar)
                .lakehouse());
        String keyB = InfraFixtures.sparkJarKey(LakehouseApp.build(
                        InfraFixtures.appWithAlertEmail(), InfraFixtures.dummyJar(a), otherSparkJar, insightsJar)
                .lakehouse());

        assertNotEquals(keyA, keyB, "a different Spark jar must produce a different asset");
    }
}
