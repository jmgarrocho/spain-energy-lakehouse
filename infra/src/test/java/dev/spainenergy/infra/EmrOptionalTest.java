package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.ALERT_EMAIL;
import static dev.spainenergy.infra.InfraFixtures.appWithContext;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Template;

/** {@code -c emr=false}: the stack deploys without EMR Serverless, whose vCPU quota can be 0 (ADR-006, #33). */
class EmrOptionalTest {

    @TempDir
    static Path tempDir;

    private static LakehouseApp.Stacks stacks;
    private static Template lakehouse;

    @BeforeAll
    static void synth() throws IOException {
        stacks = InfraFixtures.synth(appWithContext(Map.of("alertEmail", ALERT_EMAIL, "emr", "false")), tempDir);
        lakehouse = Template.fromStack(stacks.lakehouse());
    }

    @Test
    void noEmrServerlessApplication() {
        lakehouse.resourceCountIs("AWS::EMRServerless::Application", 0);
        assertNull(stacks.lakehouse().sparkJobs());
    }

    @Test
    void transformRequestFailsWithTransformUnavailable() {
        Map<String, Object> machine = StateMachineFixtures.definition(lakehouse);
        List<Map<String, Object>> fails = StateMachineFixtures.statesOfType(machine, "Fail");
        assertTrue(
                fails.stream().anyMatch(f -> DailyPipeline.TRANSFORM_UNAVAILABLE.equals(f.get("Error"))),
                "a transform request must fail as " + DailyPipeline.TRANSFORM_UNAVAILABLE + ": " + fails);
        String definition = String.valueOf(machine);
        assertFalse(definition.contains("emr-serverless"), "no Spark job state without EMR: " + definition);
        assertFalse(definition.contains("InsightsHandler"), definition);
    }

    @Test
    void stateMachineGetsNoEmrPermissions() {
        String policies = String.valueOf(lakehouse.findResources("AWS::IAM::Policy"));
        assertFalse(policies.contains("emr-serverless:"), "no EMR Serverless action without EMR: " + policies);
    }

    @Test
    void emrIsDeployedByDefault() throws IOException {
        Path dir = Files.createTempDirectory(tempDir, "default");
        LakehouseApp.Stacks withEmr = InfraFixtures.synth(InfraFixtures.appWithAlertEmail(), dir);
        Template.fromStack(withEmr.lakehouse()).resourceCountIs("AWS::EMRServerless::Application", 1);
    }

    @Test
    void emrContextMustBeABoolean() throws IOException {
        Path dir = Files.createTempDirectory(tempDir, "invalid");
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class,
                () -> InfraFixtures.synth(appWithContext(Map.of("alertEmail", ALERT_EMAIL, "emr", "no")), dir));
        assertTrue(e.getMessage().contains("emr"), e.getMessage());
        assertEquals(true, LakehouseApp.emr(appWithContext(Map.of("emr", "true"))));
    }
}
