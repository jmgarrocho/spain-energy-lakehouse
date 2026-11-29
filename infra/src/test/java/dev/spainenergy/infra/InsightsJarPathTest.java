package dev.spainenergy.infra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Story #26, criterion 6 (jar): the insights jar comes in like the other jars, through the optional context
 * {@code insightsJar}, defaulting to the shaded jar of the project version; a missing jar fails synth with a message
 * naming {@code mvn -B package}.
 */
class InsightsJarPathTest {

    @TempDir
    Path tempDir;

    @Test
    void contextKeyIsInsightsJar() {
        assertEquals("insightsJar", LakehouseApp.INSIGHTS_JAR);
    }

    @Test
    void derivesTheJarNameFromTheProjectVersion() {
        assertEquals(
                Path.of("..", "insights", "target", "insights-0.2.0.jar"), LakehouseApp.insightsJar(null, "0.2.0"));
    }

    @Test
    void contextValueWins() {
        assertEquals(
                Path.of("/tmp/custom-insights.jar"), LakehouseApp.insightsJar("/tmp/custom-insights.jar", "0.2.0"));
    }

    @Test
    void failsClearlyWithoutContextOrVersion() {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> LakehouseApp.insightsJar(null, " "));
        assertTrue(e.getMessage().contains("insightsJar"), e.getMessage());
    }

    @Test
    void missingInsightsJarFailsSynthNamingMvnPackage() throws IOException {
        Path missing = tempDir.resolve("insights-0.2.0.jar");

        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class,
                () -> LakehouseApp.build(
                        InfraFixtures.appWithAlertEmail(),
                        InfraFixtures.dummyJar(tempDir),
                        InfraFixtures.dummySparkJar(tempDir),
                        missing));
        assertTrue(
                e.getMessage().contains("mvn -B package"), "the message must say how to build it: " + e.getMessage());
        assertTrue(e.getMessage().contains(missing.toString()), "the message must name the path: " + e.getMessage());
    }
}
