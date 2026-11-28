package dev.spainenergy.infra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Default ingestion jar path comes from the project version, never a hard-coded one (decided in #5). */
class IngestionJarPathTest {

    @Test
    void derivesTheJarNameFromTheProjectVersion() {
        assertEquals(
                Path.of("..", "ingestion", "target", "ingestion-0.2.0.jar"), LakehouseApp.ingestionJar(null, "0.2.0"));
    }

    @Test
    void contextValueWins() {
        assertEquals(Path.of("/tmp/custom.jar"), LakehouseApp.ingestionJar("/tmp/custom.jar", "0.2.0"));
    }

    @Test
    void failsClearlyWithoutContextOrVersion() {
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> LakehouseApp.ingestionJar(null, " "));
        assertTrue(e.getMessage().contains("ingestionJar"), e.getMessage());
    }
}
