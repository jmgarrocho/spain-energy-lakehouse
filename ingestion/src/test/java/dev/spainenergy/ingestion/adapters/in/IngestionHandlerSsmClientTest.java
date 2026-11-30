package dev.spainenergy.ingestion.adapters.in;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;

/** Story #4, review point 7: the SSM read is capped, so an AEMET run stays under the 120 s Lambda timeout. */
class IngestionHandlerSsmClientTest {

    @Test
    void ssmClientCapsTheWholeCallAtTenSeconds() {
        try (SsmClient ssm =
                IngestionHandler.ssmClientBuilder().region(Region.EU_WEST_1).build()) {
            assertEquals(
                    Optional.of(Duration.ofSeconds(10)),
                    ssm.serviceClientConfiguration().overrideConfiguration().apiCallTimeout());
        }
    }
}
