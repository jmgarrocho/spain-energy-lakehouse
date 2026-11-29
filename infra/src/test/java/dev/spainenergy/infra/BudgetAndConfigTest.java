package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.ALERT_EMAIL;
import static dev.spainenergy.infra.InfraFixtures.dummyJar;
import static dev.spainenergy.infra.InfraFixtures.dummySparkJar;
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
import software.amazon.awscdk.assertions.Match;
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
        budget.resourceCountIs("AWS::Budgets::Budget", 1);
        Template.fromStack(stacks.lakehouse()).resourceCountIs("AWS::Budgets::Budget", 0);
    }

    @Test
    void budgetStackDeploysWithoutBootstrap() {
        // The default synthesizer adds a BootstrapVersion parameter and a CheckBootstrapVersion rule.
        Map<String, Object> json = budget.toJSON();
        assertFalse(
                String.valueOf(json.get("Parameters")).contains("BootstrapVersion"),
                "the budget stack must not require cdk bootstrap");
        assertFalse(
                String.valueOf(json.get("Rules")).contains("CheckBootstrapVersion"),
                "the budget stack must not require cdk bootstrap");
        assertTrue(
                String.valueOf(Template.fromStack(stacks.lakehouse()).toJSON().get("Parameters"))
                        .contains("BootstrapVersion"),
                "sanity check: the lakehouse stack (with the Lambda asset) does use bootstrap");
    }

    @Test
    void testsRunWithTheFeatureFlagsOfCdkJson() {
        assertTrue(
                Boolean.TRUE.equals(stacks.lakehouse().getNode().tryGetContext("@aws-cdk/aws-iam:minimizePolicies")),
                "cdk.json feature flags must reach the test App");
    }

    @Test
    void monthlyCostBudgetOfOneUsd() {
        budget.hasResourceProperties(
                "AWS::Budgets::Budget",
                Match.objectLike(Map.of(
                        "Budget",
                        Match.objectLike(Map.of(
                                "BudgetType", "COST",
                                "TimeUnit", "MONTHLY",
                                "BudgetLimit", Map.of("Amount", 1, "Unit", "USD"))))));
    }

    @Test
    void emailsAlertEmailOnActualAndForecastedSpendOver100Percent() {
        budget.hasResourceProperties(
                "AWS::Budgets::Budget",
                Match.objectLike(Map.of(
                        "NotificationsWithSubscribers",
                        Match.arrayWith(List.of(notification("ACTUAL"), notification("FORECASTED"))))));
    }

    private static Object notification(String type) {
        return Match.objectLike(Map.of(
                "Notification",
                        Match.objectLike(Map.of(
                                "NotificationType", type, "ComparisonOperator", "GREATER_THAN", "Threshold", 100)),
                "Subscribers", Match.arrayWith(List.of(Map.of("SubscriptionType", "EMAIL", "Address", ALERT_EMAIL)))));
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
