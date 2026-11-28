package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.render;
import static dev.spainenergy.infra.StateMachineFixtures.stateMachineId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #9, criterion 5: failed, timed-out and aborted executions reach the existing failure queue (whose alarm
 * emails through SNS, see {@link FailureAlertingTest}), and an execution cannot hang forever.
 */
class PipelineFailureAlertingTest {

    @TempDir
    static Path tempDir;

    private static Template template;
    private static String queueArn;
    private static String ruleId;
    private static Map<String, Object> rule;
    private static Map<?, ?> pattern;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
        queueArn = "${" + onlyLogicalId(template, "AWS::SQS::Queue") + ".Arn}";

        List<String> ids = new ArrayList<>();
        template.findResources("AWS::Events::Rule").forEach((id, res) -> {
            Object p = props(res).get("EventPattern");
            if (p instanceof Map<?, ?> m
                    && InfraFixtures.asList(m.get("source")).contains("aws.states")) {
                ids.add(id);
            }
        });
        assertEquals(1, ids.size(), "expected exactly one EventBridge rule on source aws.states, found " + ids);
        ruleId = ids.get(0);
        rule = props(template.findResources("AWS::Events::Rule").get(ruleId));
        pattern = (Map<?, ?>) rule.get("EventPattern");
    }

    private static Map<?, ?> detail() {
        Object detail = pattern.get("detail");
        assertTrue(detail instanceof Map<?, ?>, "the rule must filter on detail, pattern was " + pattern);
        return (Map<?, ?>) detail;
    }

    @Test
    void ruleMatchesStepFunctionsExecutionStatusChangeEvents() {
        assertEquals(List.of("aws.states"), pattern.get("source"));
        assertEquals(List.of("Step Functions Execution Status Change"), pattern.get("detail-type"));
    }

    @Test
    void ruleMatchesFailedTimedOutAndAbortedExecutions() {
        Set<Object> statuses = new HashSet<>(InfraFixtures.asList(detail().get("status")));

        assertEquals(Set.of("FAILED", "TIMED_OUT", "ABORTED"), statuses);
    }

    @Test
    void ruleIgnoresSucceededAndRunningExecutions() {
        List<?> statuses = InfraFixtures.asList(detail().get("status"));

        assertFalse(statuses.isEmpty(), "without a status filter every execution would alert");
        assertFalse(statuses.contains("SUCCEEDED"));
        assertFalse(statuses.contains("RUNNING"));
    }

    @Test
    void ruleIsScopedToTheDailyPipeline() {
        String smId = stateMachineId(template);
        List<String> arns = InfraFixtures.asList(detail().get("stateMachineArn")).stream()
                .map(InfraFixtures::render)
                .toList();

        assertEquals(1, arns.size(), "the rule must match one state machine, was " + arns);
        assertTrue(
                arns.get(0).equals("${" + smId + "}") || arns.get(0).equals("${" + smId + ".Arn}"),
                "the rule must match only " + smId + ", was " + arns);
    }

    @Test
    void ruleSendsTheEventToTheExistingFailureQueue() {
        template.resourceCountIs("AWS::SQS::Queue", 1);
        List<?> targets = InfraFixtures.asList(rule.get("Targets"));

        assertEquals(1, targets.size(), "the rule must have exactly one target: " + targets);
        assertEquals(queueArn, render(((Map<?, ?>) targets.get(0)).get("Arn")));
    }

    @Test
    void ruleIsEnabled() {
        Object state = rule.get("State");
        assertTrue(state == null || "ENABLED".equals(state), "the rule must be enabled, was " + state);
    }

    @Test
    void executionHasATimeoutSoAStuckRunCannotHangForever() {
        Object timeout = StateMachineFixtures.definition(template).get("TimeoutSeconds");

        assertTrue(timeout instanceof Number, "the state machine definition must set TimeoutSeconds");
        int seconds = ((Number) timeout).intValue();
        // Long enough for one Lambda timeout (120 s) with its retries; shorter than the next daily run.
        assertTrue(seconds > 120, "TimeoutSeconds too short for one ingestion with retries: " + seconds);
        assertTrue(seconds <= 24 * 60 * 60, "a stuck run must end before the next daily run: " + seconds);
    }
}
