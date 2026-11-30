# ADR-005: The 1 USD budget is created through the Budgets API, not as AWS::Budgets::Budget

- Status: Accepted
- Date: 2026-11-30

## Context
The cost guardrail (a 1 USD monthly budget that must exist before any other deploy) was an `AWS::Budgets::Budget`
in its own stack, deployed with `CliCredentialsStackSynthesizer` so it needed no `cdk bootstrap` (#5). At the first
deploy (#33), `cdk diff LakehouseBudget` failed CloudFormation validation: the resource type does not exist in the
project's region (`cloudformation describe-type` returns `TypeNotFoundException`). The account is an AWS Free plan
project, bound to one region: an SCP explicitly denies every other region, so the stack cannot move. The Budgets API
itself is global and answers from the account (`budgets describe-budgets` works).

## Options
1. An `AwsCustomResource` that calls the Budgets API (`CreateBudget`, `UpdateBudget`, `DeleteBudget`). Stays in CDK,
   reproducible and tested; it adds a Lambda asset, so `cdk bootstrap` must come before the budget.
2. Create the budget once with `aws budgets create-budget` and make the budget stack optional. Smallest change, but
   the guardrail leaves the infrastructure code.
3. Create it by hand in the console. Same code change as 2, and not reproducible.
4. Turn on the Free plan's advanced features to use another region. Irreversible and removes the spending limits.

## Decision
Option 1 (human decision in #33). The guardrail stays as code next to everything else, and the only cost is the
order: bootstrap (an S3 staging bucket and IAM roles, no compute) now comes before the budget.
[AwsCustomResource](https://docs.aws.amazon.com/cdk/api/v2/docs/aws-cdk-lib.custom_resources.AwsCustomResource.html),
[CreateBudget](https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_budgets_CreateBudget.html).

## Consequences
- Deploy order: `cdk bootstrap`, `LakehouseBudget`, `Lakehouse`. The bootstrap stack exists for a short time without
  a budget; it creates no billable compute.
- The custom resource role gets `budgets:ModifyBudget` on that one budget only (unverified until the deploy: an
  AccessDenied names the missing action).
- `UpdateBudget` replaces the budget but not its notifications: changing `alertEmail` means deleting the stack and
  deploying it again.
- Revisit if the project moves to a region where CloudFormation offers `AWS::Budgets::Budget`: the plain resource is
  simpler.
