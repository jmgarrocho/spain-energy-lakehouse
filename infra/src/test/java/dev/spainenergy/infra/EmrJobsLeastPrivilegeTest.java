package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.allowStatementsOf;
import static dev.spainenergy.infra.InfraFixtures.grantsOf;
import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.insightsFunctionId;
import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.render;
import static dev.spainenergy.infra.InfraFixtures.sparkRoleId;
import static dev.spainenergy.infra.InfraFixtures.stateMachineRoleId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.infra.InfraFixtures.Grant;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #10, criterion 5: what the state machine role may do to run the EMR Serverless jobs, and nothing else.
 *
 * <p>ARNs may use the partition token or a literal partition; region and account are always tokens (the stacks are
 * environment-agnostic). The application ARN may be its {@code Arn} attribute or built from its id.
 */
class EmrJobsLeastPrivilegeTest {

    private static final String SYNC_RULE = "StepFunctionsGetEventsForEMRServerlessJobRule";
    private static final String ARN_PREFIX = "arn:(aws|\\$\\{AWS::Partition\\})";
    private static final String REGION_ACCOUNT = Pattern.quote(":${AWS::Region}:${AWS::AccountId}:");

    @TempDir
    static Path tempDir;

    private static Template template;
    private static String roleId;
    private static List<Grant> grants;
    private static String app;
    private static String functionArn;
    private static String insightsArn;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
        roleId = stateMachineRoleId(template);
        grants = grantsOf(template, roleId);
        app = onlyLogicalId(template, "AWS::EMRServerless::Application");
        functionArn = "${" + ingestionFunctionId(template) + ".Arn}";
        insightsArn = "${" + insightsFunctionId(template) + ".Arn}";
    }

    private static boolean isApplication(String resource) {
        return resource.equals("${" + app + ".Arn}")
                || resource.matches(ARN_PREFIX + ":emr-serverless" + REGION_ACCOUNT
                        + Pattern.quote("/applications/${" + app + ".ApplicationId}"));
    }

    private static boolean isApplicationJobRuns(String resource) {
        String suffix = "/jobruns/*";
        return resource.endsWith(suffix) && isApplication(resource.substring(0, resource.length() - suffix.length()));
    }

    private static boolean isSyncRule(String resource) {
        return resource.matches(ARN_PREFIX + ":events" + REGION_ACCOUNT + "rule/" + SYNC_RULE);
    }

    private static boolean isSparkRole(String resource) {
        return resource.equals("${" + sparkRoleId(template) + ".Arn}");
    }

    @Test
    void stateMachineRoleCanStartJobRunsOnlyOnThisApplication() {
        List<Grant> start = grants.stream()
                .filter(g -> g.allows("emr-serverless:StartJobRun"))
                .toList();

        assertFalse(start.isEmpty(), "the state machine must be able to start job runs");
        for (Grant g : start) {
            assertEquals("emr-serverless:StartJobRun", g.action(), "no wildcard: " + g);
            assertTrue(isApplication(g.resource()), "StartJobRun only on the lakehouse application: " + g);
        }
    }

    @Test
    void stateMachineRoleCanGetAndCancelOnlyThisApplicationsJobRuns() {
        for (String action : List.of("emr-serverless:GetJobRun", "emr-serverless:CancelJobRun")) {
            List<Grant> matching = grants.stream().filter(g -> g.allows(action)).toList();
            assertFalse(matching.isEmpty(), "the .sync integration needs " + action);
            for (Grant g : matching) {
                assertEquals(action, g.action(), "no wildcard: " + g);
                assertTrue(isApplicationJobRuns(g.resource()), action + " only on this application's job runs: " + g);
            }
        }
    }

    @Test
    void stateMachineRoleCanPassOnlyTheSparkJobRoleToEmrServerless() {
        List<Map<?, ?>> passRole = allowStatementsOf(template, roleId).stream()
                .filter(st -> InfraFixtures.asList(st.get("Action")).stream()
                        .anyMatch(a -> new Grant(String.valueOf(a), "").allows("iam:PassRole")))
                .toList();

        assertEquals(1, passRole.size(), "expected one iam:PassRole statement: " + passRole);
        Map<?, ?> st = passRole.get(0);
        assertEquals(List.of("iam:PassRole"), InfraFixtures.asList(st.get("Action")), "PassRole only: " + st);
        List<?> resources = InfraFixtures.asList(st.get("Resource"));
        assertEquals(1, resources.size(), "only one role may be passed: " + st);
        assertTrue(isSparkRole(render(resources.get(0))), "only SparkJobRole may be passed: " + st);

        Map<?, ?> condition = (Map<?, ?>) st.get("Condition");
        assertTrue(condition != null && condition.get("StringEquals") instanceof Map<?, ?>, "condition: " + st);
        assertEquals(
                "emr-serverless.amazonaws.com",
                ((Map<?, ?>) condition.get("StringEquals")).get("iam:PassedToService"),
                "PassRole must be limited to EMR Serverless: " + condition);
    }

    @Test
    void stateMachineRoleCanManageOnlyTheEmrServerlessSyncRule() {
        for (String action : List.of("events:PutTargets", "events:PutRule", "events:DescribeRule")) {
            assertTrue(
                    grants.stream().anyMatch(g -> g.action().equals(action) && isSyncRule(g.resource())),
                    "the .sync integration needs " + action + " on " + SYNC_RULE);
        }
        for (Grant g : grants) {
            if (g.isService("events")) {
                assertTrue(isSyncRule(g.resource()), "events actions only on " + SYNC_RULE + ": " + g);
            }
        }
    }

    @Test
    void stateMachineRoleHasNothingElse() {
        Set<String> eventsActions = Set.of("events:PutTargets", "events:PutRule", "events:DescribeRule");
        for (Grant g : grants) {
            boolean invokeIngestion = g.action().equals("lambda:InvokeFunction")
                    && (g.resource().equals(functionArn) || g.resource().equals(functionArn + ":*"));
            boolean invokeInsights = g.action().equals("lambda:InvokeFunction")
                    && (g.resource().equals(insightsArn) || g.resource().equals(insightsArn + ":*"));
            boolean startJob = g.action().equals("emr-serverless:StartJobRun") && isApplication(g.resource());
            boolean watchJob =
                    (g.action().equals("emr-serverless:GetJobRun") || g.action().equals("emr-serverless:CancelJobRun"))
                            && isApplicationJobRuns(g.resource());
            boolean passSparkRole = g.action().equals("iam:PassRole") && isSparkRole(g.resource());
            boolean syncRule = eventsActions.contains(g.action()) && isSyncRule(g.resource());
            assertTrue(
                    invokeIngestion || invokeInsights || startJob || watchJob || passSparkRole || syncRule,
                    "unexpected state machine permission: " + g);
        }
    }

    @Test
    void sparkJobRoleCannotRunJobsItself() {
        // The job role is what the jobs run as; starting jobs or passing roles stays with the state machine.
        for (Grant g : grantsOf(template, sparkRoleId(template))) {
            assertFalse(g.isService("emr-serverless"), "SparkJobRole must not call EMR Serverless: " + g);
            assertFalse(g.allows("iam:PassRole"), "SparkJobRole must not pass roles: " + g);
        }
    }
}
