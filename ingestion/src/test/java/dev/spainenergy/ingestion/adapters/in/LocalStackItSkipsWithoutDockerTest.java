package dev.spainenergy.ingestion.adapters.in;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Criterion 6: on a machine without Docker the LocalStack tests are skipped (Testcontainers reports the class
 * as disabled with a reason), not failed. Checked as a unit test because the IT itself cannot run without Docker.
 */
class LocalStackItSkipsWithoutDockerTest {

    @Test
    void localStackTestsAreSkippedNotFailedWithoutDocker() {
        Testcontainers annotation = IngestionHandlerLocalStackIT.class.getAnnotation(Testcontainers.class);

        assertNotNull(annotation, "IT must use the Testcontainers JUnit extension");
        assertTrue(annotation.disabledWithoutDocker(), "IT must be disabled, not failed, without Docker");
    }

    @Test
    void localStackTestClassIsNamedForFailsafe() {
        assertTrue(
                IngestionHandlerLocalStackIT.class.getSimpleName().endsWith("IT"),
                "Failsafe picks up *IT classes after package");
    }
}
