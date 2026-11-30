package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.ALERT_EMAIL;
import static dev.spainenergy.infra.InfraFixtures.dummyJar;
import static dev.spainenergy.infra.InfraFixtures.dummySparkJar;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.App;
import software.amazon.awscdk.Token;
import software.amazon.awscdk.assertions.Template;

/** Criterion 6: budget first, no hard-coded secrets. */
class BudgetAndConfigTest {

    private static final Pattern ACCOUNT_ID = Pattern.compile("(?<!\\d)\\d{12}(?!\\d)");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern REGION = Pattern.compile(
            "\\b(us|eu|ap|sa|ca|me|af|il|mx)-(north|south|east|west|central|northeast|southeast|northwest|southwest)-\\d\\b");

    @TempDir
    static Path tempDir;

    private static LakehouseApp.Stacks stacks;
    private static Template budget;

    @BeforeAll
    static void synth() throws IOException {
        stacks = InfraFixtures.synth(tempDir);
        budget = Template.fromStack(stacks.budget());
    }

    @Test
    void budgetLivesInItsOwnStack() {
        assertNotSame(stacks.budget(), stacks.lakehouse());
        budget.resourceCountIs("Custom::CostBudget", 1);
        Template.fromStack(stacks.lakehouse()).resourceCountIs("Custom::CostBudget", 0);
    }

    @Test
    void noStackUsesTheCloudFormationBudgetType() {
        // AWS::Budgets::Budget is missing in the project's region (ADR-005, decided in #33).
        budget.resourceCountIs("AWS::Budgets::Budget", 0);
        Template.fromStack(stacks.lakehouse()).resourceCountIs("AWS::Budgets::Budget", 0);
    }

    @Test
    void budgetIsCreatedUpdatedAndDeletedThroughTheBudgetsApi() {
        Map<String, Object> props = props(onlyResource(budget, "Custom::CostBudget"));
        assertTrue(String.valueOf(props.get("Create")).contains("CreateBudget"), "onCreate");
        assertTrue(String.valueOf(props.get("Update")).contains("UpdateBudget"), "onUpdate");
        assertTrue(String.valueOf(props.get("Delete")).contains("DeleteBudget"), "onDelete");
        assertTrue(String.valueOf(props.get("Create")).contains(ALERT_EMAIL), "the alert email reaches the API call");
        assertEquals("false", String.valueOf(props.get("InstallLatestAwsSdk")), "no SDK download at deploy time");
    }

    @Test
    void budgetResourceMayOnlyModifyItsOwnBudget() {
        Map<String, Object> policy = props(onlyResource(budget, "AWS::IAM::Policy"));
        String statements = String.valueOf(policy.get("PolicyDocument"));
        assertTrue(statements.contains("Action=budgets:ModifyBudget"), statements);
        assertFalse(statements.contains("Resource=*"), "no wildcard resource: " + statements);
        assertTrue(statements.contains(":budget/" + BudgetStack.BUDGET_NAME), statements);
    }

    @Test
    void monthlyCostBudgetOfOneUsd() {
        Map<String, Object> request = BudgetStack.createBudgetParameters("acct", ALERT_EMAIL);
        assertEquals("acct", request.get("AccountId"));
        assertEquals(
                Map.of(
                        "BudgetName",
                        BudgetStack.BUDGET_NAME,
                        "BudgetType",
                        "COST",
                        "TimeUnit",
                        "MONTHLY",
                        "BudgetLimit",
                        Map.of("Amount", "1", "Unit", "USD")),
                request.get("Budget"));
    }

    @Test
    void emailsAlertEmailOnActualAndForecastedSpendOver100Percent() {
        List<?> notifications = (List<?>)
                BudgetStack.createBudgetParameters("acct", ALERT_EMAIL).get("NotificationsWithSubscribers");
        assertEquals(List.of(notification("ACTUAL"), notification("FORECASTED")), notifications);
    }

    private static Map<String, Object> notification(String type) {
        return Map.of(
                "Notification",
                        Map.of(
                                "NotificationType",
                                type,
                                "ComparisonOperator",
                                "GREATER_THAN",
                                "Threshold",
                                100,
                                "ThresholdType",
                                "PERCENTAGE"),
                "Subscribers", List.of(Map.of("SubscriptionType", "EMAIL", "Address", ALERT_EMAIL)));
    }

    private static Object onlyResource(Template template, String type) {
        Map<String, Map<String, Object>> found = template.findResources(type);
        assertEquals(1, found.size(), "exactly one " + type + ": " + found.keySet());
        return found.values().iterator().next();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> props(Object resource) {
        return (Map<String, Object>) ((Map<String, Object>) resource).get("Properties");
    }

    @Test
    void lakehouseStackDependsOnBudgetStack() {
        assertTrue(
                stacks.lakehouse().getDependencies().contains(stacks.budget()),
                "cdk deploy --all must create the budget before the lakehouse");
    }

    @Test
    void synthesisFailsWithClearMessageWhenAlertEmailIsMissing() throws IOException {
        Path dir = Files.createTempDirectory(tempDir, "missing");
        Path jar = dummyJar(dir);
        Path sparkJar = dummySparkJar(dir);
        Path insightsJar = InfraFixtures.dummyInsightsJar(dir);
        App app = new App();

        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> LakehouseApp.build(app, jar, sparkJar, insightsJar));
        assertTrue(e.getMessage().contains("alertEmail"), "message must name alertEmail: " + e.getMessage());
    }

    @Test
    void synthesisFailsWhenAlertEmailIsBlank() throws IOException {
        Path dir = Files.createTempDirectory(tempDir, "blank");
        Path jar = dummyJar(dir);
        Path sparkJar = dummySparkJar(dir);
        Path insightsJar = InfraFixtures.dummyInsightsJar(dir);
        App app = InfraFixtures.appWithContext(Map.of("alertEmail", "   "));

        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> LakehouseApp.build(app, jar, sparkJar, insightsJar));
        assertTrue(e.getMessage().contains("alertEmail"), "message must name alertEmail: " + e.getMessage());
    }

    @Test
    void stacksAreEnvironmentAgnostic() {
        for (var stack : List.of(stacks.budget(), stacks.lakehouse())) {
            assertTrue(Token.isUnresolved(stack.getAccount()), stack.getStackName() + " must not hard-code an account");
            assertTrue(Token.isUnresolved(stack.getRegion()), stack.getStackName() + " must not hard-code a region");
        }
    }

    @Test
    void noAccountIdRegionOrEmailIsCommitted() throws IOException {
        // Surefire runs with the module directory (infra/) as working directory.
        Path cdkJson = Path.of("cdk.json");
        assertTrue(Files.exists(cdkJson), "infra/cdk.json must exist");

        List<Path> files = new ArrayList<>(List.of(cdkJson));
        try (Stream<Path> sources = Files.walk(Path.of("src", "main"))) {
            sources.filter(Files::isRegularFile).forEach(files::add);
        }

        for (Path file : files) {
            String content = Files.readString(file);
            assertFalse(ACCOUNT_ID.matcher(content).find(), file + " contains a 12-digit account id");
            assertFalse(EMAIL.matcher(content).find(), file + " contains an email address");
            assertFalse(REGION.matcher(content).find(), file + " contains a hard-coded region");
        }
    }
}
