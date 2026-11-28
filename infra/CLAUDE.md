# infra (AWS CDK, Java 21)

Two stacks, built by `LakehouseApp`:
- `LakehouseBudget`: monthly 1 USD cost budget, email on actual or forecasted spend over 100 %.
- `Lakehouse` (depends on the budget stack, so `cdk deploy --all` creates the budget first): S3 lake bucket
  (`bronze/`, `silver/`, `gold/`), Glue databases `silver` and `gold`, ingestion Lambda, the `DailyPipeline`
  state machine, Spark job role (EMR Serverless), daily EventBridge Scheduler schedule, SQS failure queue, alarm
  and SNS email topic.

Rules:
- Required context `alertEmail` (`-c alertEmail=<email>`); never commit it, an account id or a region.
  Account and region come from the CLI profile (`CDK_DEFAULT_ACCOUNT`, `CDK_DEFAULT_REGION`).
- Cost: no VPC on Lambdas, every log group `RetentionDays.ONE_WEEK`, no Glue jobs, no MWAA. Tests enforce the first two.
- IAM: explicit `PolicyStatement`s, no `grantReadWrite`-style helpers that add extra actions; the Spark role never
  gets `glue:CreateDatabase`/`DeleteDatabase` (CDK owns the databases, decided in #6).
- The bucket and both Glue databases are `RETAIN`: after deleting the stack, delete the databases by hand (or
  `cdk import` them) before deploying again (decided in #5).
- `DailyPipeline` (#9): Standard state machine started by the schedule with `{}`. Optional input
  `{"dates": ["YYYY-MM-DD", ...], "transform": true}`; days run one at a time (`MaxConcurrency` 1, decided in #7).
  `transform` defaults to false (EMR Serverless only for demo runs); the transform step is a placeholder until #10.
  An empty `dates` list or a non-boolean `transform` fails as `InvalidInput` (decided in #9); a non-list `dates`
  fails with `States.Runtime` in `CountDates`. Both send the alert.
  Execution timeout 2 h: split long backfills into several executions (rough guide, unverified: months of days
  without transform, a few weeks with it; revisit with real EMR times in #10). The `Map` discards its per-day results.
  Retries live in the state machine (the Lambda has async retries set to 0 and no DLQ): the CDK default retrier
  for Lambda service errors (fast: 2 s, x2, 6 retries), then a slow one for throttling and REE outages (30 s, x2,
  3 retries), decided in #9. Failure alerts: an EventBridge rule on
  FAILED / TIMED_OUT / ABORTED executions sends to the failure queue (a `Catch` cannot see timeouts or aborts).
  Run a backfill by hand: `aws stepfunctions start-execution --state-machine-arn <arn> --input '{"dates": [...]}'`.
- Feature flags in `cdk.json`: only the `cdk init` recommended flags for the services in use (core, S3, IAM, Lambda,
  SNS subscriptions, CloudWatch actions, and from #9 Events and Step Functions), decided in #5. **When a story adds a service (Step Functions, EMR, ...),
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
  Then smoke-test the pipeline once (ask first; it calls REE and writes bronze): start an execution with `{}` and one
  with `{"dates": ["2025-10-26"]}`, and one with `{"dates": []}` that must fail as `InvalidInput` and send the email.
  This is the only check of the intrinsics (`States.StringToJson('[null]')`, `States.JsonMerge` with
  `$$.Execution.Input`, a null `date` reaching the Lambda) against the real service: `AslSimulator` only checks the
  definition against our reading of the spec (decided in #9).
- `AWS::Budgets::Budget` is assumed to deploy from any region (unverified: the CloudFormation page does not say).
