package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.grantsOf;
import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.insightsFunctionId;
import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.render;
import static dev.spainenergy.infra.StateMachineFixtures.stateMachineId;
import static dev.spainenergy.infra.StateMachineFixtures.stateMachineProps;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.infra.InfraFixtures.Grant;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #9, criterion 6 (IAM): the state machine may only invoke the ingestion Lambda, the schedule may only start
 * this state machine, EventBridge may only send to the failure queue.
 */
class PipelineLeastPrivilegeTest {

    @TempDir
    static Path tempDir;

    private static Template template;
    private static String functionArn;
    private static String insightsArn;
    private static String stateMachineArnRef;
    private static String queueArn;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
        functionArn = "${" + ingestionFunctionId(template) + ".Arn}";
        insightsArn = "${" + insightsFunctionId(template) + ".Arn}";
        stateMachineArnRef = "${" + stateMachineId(template) + "}";
        queueArn = "${" + onlyLogicalId(template, "AWS::SQS::Queue") + ".Arn}";
    }

    /** Logical id from a rendered {@code ${Role.Arn}}. */
    private static String roleIdFromArn(Object roleArn) {
        String rendered = render(roleArn);
        assertTrue(rendered.startsWith("${") && rendered.endsWith(".Arn}"), "role must be a GetAtt: " + rendered);
        return rendered.substring(2, rendered.length() - ".Arn}".length());
    }

    private static List<Object> managedPolicies(String roleId) {
        return new ArrayList<>(InfraFixtures.asList(
                props(template.findResources("AWS::IAM::Role").get(roleId)).get("ManagedPolicyArns")));
    }

    private static boolean isStateMachine(String resource) {
        return resource.equals(stateMachineArnRef) || resource.equals("${" + stateMachineId(template) + ".Arn}");
    }

    // ---------------------------------------------------------------- state machine role

    // Since #10 the role also runs the EMR Serverless jobs: the full allow-list is in EmrJobsLeastPrivilegeTest.
    @Test
    void stateMachineRoleMayOnlyInvokeTheIngestionAndInsightsLambdas() {
        String roleId = roleIdFromArn(stateMachineProps(template).get("RoleArn"));
        List<Grant> grants = grantsOf(template, roleId).stream()
                .filter(g -> g.isService("lambda"))
                .toList();

        assertTrue(
                grants.stream()
                        .anyMatch(g -> g.action().equals("lambda:InvokeFunction")
                                && g.resource().equals(functionArn)),
                "the state machine must be able to invoke the ingestion Lambda");
        // #26: the Insights step after gold.
        assertTrue(
                grants.stream()
                        .anyMatch(g -> g.action().equals("lambda:InvokeFunction")
                                && g.resource().equals(insightsArn)),
                "the state machine must be able to invoke the insights Lambda");
        for (Grant g : grants) {
            assertEquals("lambda:InvokeFunction", g.action(), "unexpected state machine Lambda permission: " + g);
            assertTrue(
                    g.resource().equals(functionArn)
                            || g.resource().equals(functionArn + ":*")
                            || g.resource().equals(insightsArn)
                            || g.resource().equals(insightsArn + ":*"),
                    "the state machine may only invoke the ingestion and insights Lambdas (and versions): " + g);
        }
        assertTrue(managedPolicies(roleId).isEmpty(), "no managed policies on the state machine role");
    }

    @Test
    void stateMachineRoleIsTrustedOnlyByStepFunctions() {
        String roleId = roleIdFromArn(stateMachineProps(template).get("RoleArn"));
        String trust = String.valueOf(
                props(template.findResources("AWS::IAM::Role").get(roleId)).get("AssumeRolePolicyDocument"));

        assertTrue(trust.contains("states.amazonaws.com"), "trust policy: " + trust);
        assertFalse(trust.contains("lambda.amazonaws.com") || trust.contains("scheduler.amazonaws.com"), trust);
    }

    // ---------------------------------------------------------------- schedule role

    @Test
    void scheduleRoleMayOnlyStartThisStateMachine() {
        Map<?, ?> target = (Map<?, ?>) props(template.findResources("AWS::Scheduler::Schedule")
                        .get(onlyLogicalId(template, "AWS::Scheduler::Schedule")))
                .get("Target");
        String roleId = roleIdFromArn(target.get("RoleArn"));
        List<Grant> grants = grantsOf(template, roleId);

        assertTrue(
                grants.stream()
                        .anyMatch(g -> g.action().equals("states:StartExecution") && isStateMachine(g.resource())),
                "the schedule must be able to start the DailyPipeline");
        for (Grant g : grants) {
            boolean startThisMachine = g.action().equals("states:StartExecution") && isStateMachine(g.resource());
            // Scheduler sends undeliverable events to its DLQ with the execution role.
            boolean sendToItsDlq =
                    g.action().equals("sqs:SendMessage") && g.resource().equals(queueArn);
            assertTrue(startThisMachine || sendToItsDlq, "unexpected schedule permission: " + g);
        }
        assertTrue(managedPolicies(roleId).isEmpty(), "no managed policies on the schedule role");
    }

    @Test
    void scheduleRoleCannotInvokeTheIngestionLambdaAnymore() {
        Map<?, ?> target = (Map<?, ?>) props(template.findResources("AWS::Scheduler::Schedule")
                        .get(onlyLogicalId(template, "AWS::Scheduler::Schedule")))
                .get("Target");
        for (Grant g : grantsOf(template, roleIdFromArn(target.get("RoleArn")))) {
            assertFalse(g.allows("lambda:InvokeFunction"), "the schedule no longer invokes the Lambda: " + g);
        }
    }

    // ---------------------------------------------------------------- EventBridge -> failure queue

    @Test
    void eventBridgeMaySendOnlyToTheFailureQueueAndOnlyFromThePipelineRule() {
        String queueRef = "${" + onlyLogicalId(template, "AWS::SQS::Queue") + "}";
        Set<String> sqsSendActions = Set.of("sqs:SendMessage", "sqs:GetQueueAttributes", "sqs:GetQueueUrl");
        Set<String> ruleIds = template.findResources("AWS::Events::Rule").keySet();

        int eventsStatements = 0;
        for (Map<String, Object> policy :
                template.findResources("AWS::SQS::QueuePolicy").values()) {
            Map<String, Object> p = props(policy);
            List<String> queues = InfraFixtures.asList(p.get("Queues")).stream()
                    .map(InfraFixtures::render)
                    .toList();
            assertEquals(List.of(queueRef), queues, "queue policies may only cover the failure queue");
            Map<?, ?> document = (Map<?, ?>) p.get("PolicyDocument");
            for (Object s : InfraFixtures.asList(document.get("Statement"))) {
                Map<?, ?> statement = (Map<?, ?>) s;
                if (!"Allow".equals(statement.get("Effect"))) {
                    continue;
                }
                String principal = String.valueOf(statement.get("Principal"));
                assertTrue(
                        principal.contains("events.amazonaws.com"),
                        "only EventBridge may be allowed on the failure queue, found " + principal);
                eventsStatements++;
                for (Object action : InfraFixtures.asList(statement.get("Action"))) {
                    assertTrue(sqsSendActions.contains(action), "EventBridge may only send messages: " + action);
                }
                for (Object resource : InfraFixtures.asList(statement.get("Resource"))) {
                    assertEquals(queueArn, render(resource));
                }
                // Condition {ArnEquals: {aws:SourceArn: {Fn::GetAtt: [<rule>, Arn]}}}
                String condition = String.valueOf(statement.get("Condition"));
                assertTrue(
                        condition.contains("aws:SourceArn") && ruleIds.stream().anyMatch(condition::contains),
                        "the queue policy must be limited to the pipeline rule (aws:SourceArn): " + condition);
            }
        }
        assertTrue(eventsStatements > 0, "EventBridge needs a queue policy to send to the failure queue");
    }

    @Test
    void pipelineRuleTargetNeedsNoRole() {
        // SQS targets use the queue's resource policy; a role on the target would be an extra permission path.
        template.findResources("AWS::Events::Rule").forEach((id, res) -> {
            for (Object target : InfraFixtures.asList(props(res).get("Targets"))) {
                assertFalse(((Map<?, ?>) target).containsKey("RoleArn"), id + " target must not assume a role");
            }
        });
    }
}
