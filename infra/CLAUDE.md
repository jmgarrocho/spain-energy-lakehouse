# infra (AWS CDK, Java 21)

Two stacks, built by `LakehouseApp`:
- `LakehouseBudget`: monthly 1 USD cost budget, email on actual or forecasted spend over 100 %.
- `Lakehouse` (depends on the budget stack, so `cdk deploy --all` creates the budget first): S3 lake bucket
  (`bronze/`, `silver/`, `gold/`), Glue databases `silver` and `gold`, ingestion Lambda, Spark job role
  (EMR Serverless), daily EventBridge Scheduler schedule, SQS failure queue, alarm and SNS email topic.

Rules:
- Required context `alertEmail` (`-c alertEmail=<email>`); never commit it, an account id or a region.
  Account and region come from the CLI profile (`CDK_DEFAULT_ACCOUNT`, `CDK_DEFAULT_REGION`).
- Cost: no VPC on Lambdas, every log group `RetentionDays.ONE_WEEK`, no Glue jobs, no MWAA. Tests enforce the first two.
- IAM: explicit `PolicyStatement`s, no `grantReadWrite`-style helpers that add extra actions; the Spark role never
  gets `glue:CreateDatabase`/`DeleteDatabase` (CDK owns the databases, decided in #6).
- The bucket and both Glue databases are `RETAIN`: after deleting the stack, delete the databases by hand (or
  `cdk import` them) before deploying again (decided in #5).
- The schedule targets the Lambda directly until Step Functions arrives (#9).
- Feature flags in `cdk.json`: only the `cdk init` recommended flags for the services in use (core, S3, IAM, Lambda,
  SNS subscriptions, CloudWatch actions), decided in #5. **When a story adds a service (Step Functions, EMR, ...),
  add its recommended flags before its first deploy**: list them with `cdk flags --unstable=flags`.
- Tests: `assertions.Template` on the synthesized stacks, a dummy jar as the Lambda asset, and the `cdk.json` flags
  loaded into the test `App`. Needs Node.js (JSII).

Commands (from `infra/`, after `mvn -B package` at the root so the ingestion jar exists):
- `cdk synth -c alertEmail=<email>`; `cdk diff -c alertEmail=<email>`
- Deploy order (every step is a deploy: ask the human first):
  1. `cdk deploy LakehouseBudget -c alertEmail=<email>`: `CliCredentialsStackSynthesizer`, no bootstrap needed,
     so the budget exists before any other deploy (decided in #5; a test checks it).
  2. `cdk bootstrap` once per account and region (the `CDKToolkit` stack: staging bucket for the Lambda jar).
  3. `cdk deploy Lakehouse -c alertEmail=<email>`.
  After the first deploy, confirm the SNS subscription email (budget emails need no confirmation, unverified).
- `AWS::Budgets::Budget` is assumed to deploy from any region (unverified: the CloudFormation page does not say).
