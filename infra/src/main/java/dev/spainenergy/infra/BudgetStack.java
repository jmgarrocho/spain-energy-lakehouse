package dev.spainenergy.infra;

import java.util.List;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.services.budgets.CfnBudget;
import software.constructs.Construct;

/**
 * Cost guardrail: a monthly 1 USD cost budget that emails when actual or forecasted spend passes 100 %.
 * Its own stack so it exists before anything else is deployed.
 * Docs: https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-budgets-budget.html
 */
public final class BudgetStack extends Stack {

    static final double LIMIT_USD = 1;

    public BudgetStack(Construct scope, String id, StackProps props, String alertEmail) {
        super(scope, id, props);
        CfnBudget.Builder.create(this, "MonthlyCostBudget")
                .budget(CfnBudget.BudgetDataProperty.builder()
                        .budgetName("spain-energy-lakehouse-monthly")
                        .budgetType("COST")
                        .timeUnit("MONTHLY")
                        .budgetLimit(CfnBudget.SpendProperty.builder()
                                .amount(LIMIT_USD)
                                .unit("USD")
                                .build())
                        .build())
                .notificationsWithSubscribers(List.of(notify("ACTUAL", alertEmail), notify("FORECASTED", alertEmail)))
                .build();
    }

    private static CfnBudget.NotificationWithSubscribersProperty notify(String type, String email) {
        return CfnBudget.NotificationWithSubscribersProperty.builder()
                .notification(CfnBudget.NotificationProperty.builder()
                        .notificationType(type)
                        .comparisonOperator("GREATER_THAN")
                        .threshold(100)
                        .thresholdType("PERCENTAGE")
                        .build())
                .subscribers(List.of(CfnBudget.SubscriberProperty.builder()
                        .subscriptionType("EMAIL")
                        .address(email)
                        .build()))
                .build();
    }
}
