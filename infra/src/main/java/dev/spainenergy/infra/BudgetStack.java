package dev.spainenergy.infra;

import java.util.List;
import java.util.Map;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.customresources.AwsCustomResource;
import software.amazon.awscdk.customresources.AwsCustomResourcePolicy;
import software.amazon.awscdk.customresources.AwsSdkCall;
import software.amazon.awscdk.customresources.PhysicalResourceId;
import software.amazon.awscdk.services.iam.PolicyStatement;
import software.amazon.awscdk.services.logs.LogGroup;
import software.amazon.awscdk.services.logs.RetentionDays;
import software.constructs.Construct;

/**
 * Cost guardrail: a monthly 1 USD cost budget that emails when actual or forecasted spend passes 100 %.
 * Its own stack so it exists before anything else is deployed.
 *
 * <p>Created through the AWS Budgets API from an {@link AwsCustomResource}, not as {@code AWS::Budgets::Budget}:
 * CloudFormation does not offer that resource type in every region (it is missing in the project's region, and the
 * account's SCP denies every other region), while the Budgets API is global (ADR-005, decided in #33).
 * Docs: https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_budgets_CreateBudget.html
 */
public final class BudgetStack extends Stack {

    static final String BUDGET_NAME = "spain-energy-lakehouse-monthly";
    static final String LIMIT_USD = "1";
    /** Every Budgets write (create, update, delete, notifications) needs this one action (unverified until deploy). */
    static final String MODIFY_BUDGET = "budgets:ModifyBudget";

    public BudgetStack(Construct scope, String id, StackProps props, String alertEmail) {
        super(scope, id, props);
        String account = getAccount();
        LogGroup logs = LogGroup.Builder.create(this, "BudgetResourceLogs")
                .retention(RetentionDays.ONE_WEEK)
                .build();
        AwsCustomResource.Builder.create(this, "MonthlyCostBudget")
                .resourceType("Custom::CostBudget")
                .installLatestAwsSdk(false)
                .logGroup(logs)
                .onCreate(call("CreateBudget", createBudgetParameters(account, alertEmail)))
                // UpdateBudget only replaces the budget itself; a change of alertEmail needs a new budget
                // (delete the stack and deploy it again).
                .onUpdate(call("UpdateBudget", Map.of("AccountId", account, "NewBudget", budget())))
                .onDelete(call("DeleteBudget", Map.of("AccountId", account, "BudgetName", BUDGET_NAME)))
                .policy(AwsCustomResourcePolicy.fromStatements(List.of(PolicyStatement.Builder.create()
                        .actions(List.of(MODIFY_BUDGET))
                        .resources(List.of("arn:" + getPartition() + ":budgets::" + account + ":budget/" + BUDGET_NAME))
                        .build())))
                .build();
    }

    /** The {@code CreateBudget} request: the budget and its two email notifications. */
    static Map<String, Object> createBudgetParameters(String accountId, String alertEmail) {
        return Map.of(
                "AccountId", accountId,
                "Budget", budget(),
                "NotificationsWithSubscribers",
                        List.of(notify("ACTUAL", alertEmail), notify("FORECASTED", alertEmail)));
    }

    private static Map<String, Object> budget() {
        return Map.of(
                "BudgetName",
                BUDGET_NAME,
                "BudgetType",
                "COST",
                "TimeUnit",
                "MONTHLY",
                "BudgetLimit",
                Map.of("Amount", LIMIT_USD, "Unit", "USD"));
    }

    private static Map<String, Object> notify(String type, String email) {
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
                "Subscribers", List.of(Map.of("SubscriptionType", "EMAIL", "Address", email)));
    }

    private static AwsSdkCall call(String action, Map<String, Object> parameters) {
        return AwsSdkCall.builder()
                .service("Budgets")
                .action(action)
                .parameters(parameters)
                .physicalResourceId(PhysicalResourceId.of(BUDGET_NAME))
                .build();
    }
}
