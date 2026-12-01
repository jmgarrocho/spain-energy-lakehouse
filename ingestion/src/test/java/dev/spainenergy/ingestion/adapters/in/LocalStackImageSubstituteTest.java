package dev.spainenergy.ingestion.adapters.in;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.testcontainers.utility.DockerImageName;

/**
 * Criterion 1 of #38 (Floci spike), the part that runs without Docker: the image chosen with
 * {@code -Dlocalstack.image} is declared a compatible substitute for {@code localstack/localstack}, so
 * {@code LocalStackContainer} accepts {@code floci/floci:2.6.0} instead of rejecting it; the default stays
 * {@code localstack/localstack:4.12}. The run against Floci itself is manual (needs Docker).
 *
 * <p>API under test: {@code IngestionHandlerLocalStackIT.localStackImage(String)}, called by the IT's
 * {@code @Container} field with the {@code localstack.image} system property ({@code null} when unset).
 */
class LocalStackImageSubstituteTest {

    private static final DockerImageName LOCALSTACK = DockerImageName.parse("localstack/localstack");

    @Test
    void flociImageIsAcceptedAsLocalStackSubstitute() {
        DockerImageName image = IngestionHandlerLocalStackIT.localStackImage("floci/floci:2.6.0");

        assertTrue(image.isCompatibleWith(LOCALSTACK), "Floci must be declared compatible with localstack");
        // The same check LocalStackContainer runs in its constructor.
        assertDoesNotThrow(() -> image.assertCompatibleWith(LOCALSTACK));
    }

    @Test
    void flociImageKeepsItsOwnNameAndTag() {
        DockerImageName image = IngestionHandlerLocalStackIT.localStackImage("floci/floci:2.6.0");

        assertEquals("floci/floci", image.getUnversionedPart(), "the container must pull Floci, not LocalStack");
        assertEquals("2.6.0", image.getVersionPart());
    }

    @Test
    void defaultImageIsLocalStack412WhenPropertyIsUnset() {
        DockerImageName image = IngestionHandlerLocalStackIT.localStackImage(null);

        assertEquals("localstack/localstack:4.12", image.asCanonicalNameString());
        assertTrue(image.isCompatibleWith(LOCALSTACK));
    }

    @Test
    void explicitLocalStackImageStillWorks() {
        DockerImageName image = IngestionHandlerLocalStackIT.localStackImage("localstack/localstack:4.12");

        assertEquals("localstack/localstack:4.12", image.asCanonicalNameString());
        assertDoesNotThrow(() -> image.assertCompatibleWith(LOCALSTACK));
    }

    @Test
    void parentPomKeepsLocalStack412AsDefaultImage() throws IOException {
        // Surefire runs in the module directory; the image is pinned in the parent pom properties.
        String parentPom = Files.readString(Path.of("..", "pom.xml"));

        assertTrue(
                parentPom.contains("<localstack.image>localstack/localstack:4.12</localstack.image>"),
                "the default image changes only if the spike says go");
    }
}
