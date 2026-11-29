# infra (AWS CDK, Java 21)

Two stacks, built by `LakehouseApp`:
- `LakehouseBudget`: monthly 1 USD cost budget, email on actual or forecasted spend over 100 %.
- `Lakehouse` (depends on the budget stack, so `cdk deploy --all` creates the budget first): S3 lake bucket
  (`bronze/`, `silver/`, `gold/`), Glue databases `silver` and `gold`, ingestion Lambda, the `DailyPipeline`
  state machine, the Spark jobs (`SparkJobs`: EMR Serverless application, the `spark-jobs` `-all` jar as an S3 asset,
  `SparkJobRole`), daily EventBridge Scheduler schedule, SQS failure queue, alarm and SNS email topic.

Rules:
- Required context `alertEmail` (`-c alertEmail=<email>`); never commit it, an account id or a region.
  Optional `ingestionJar` / `sparkJobsJar`: default to the jars `mvn -B package` builds for the project version.
  Account and region come from the CLI profile (`CDK_DEFAULT_ACCOUNT`, `CDK_DEFAULT_REGION`).
- Cost: no VPC on Lambdas, every log group `RetentionDays.ONE_WEEK`, no Glue jobs, no MWAA. Tests enforce the first two.
- IAM: explicit `PolicyStatement`s, no `grantReadWrite`-style helpers that add extra actions; the Spark role never
  gets `glue:CreateDatabase`/`DeleteDatabase` (CDK owns the databases, decided in #6).
- The bucket and both Glue databases are `RETAIN`: after deleting the stack, delete the databases by hand (or
  `cdk import` them) before deploying again (decided in #5).
- `DailyPipeline` (#9): Standard state machine started by the schedule with `{}`. Optional input
  `{"dates": ["YYYY-MM-DD", ...], "transform": true}`; days run one at a time (`MaxConcurrency` 1, decided in #7).
  `transform` defaults to false (EMR Serverless only for demo runs). With `transform: true` each day runs
  `BronzeToSilver` then `SilverToGold` (`startJobRun.sync`, #10) for the date the ingestion resolved; a failed or
  timed-out job run (`ExecutionTimeoutMinutes` 30) fails the execution and sends the alert, with no retry.
  Two executions are not prevented from overlapping (accepted in #10; transform runs are manual demo runs). Two
  gold runs that overlap fail a dimension commit and send the alert. But an `Ingest` that overwrites a day's
  bronze while another execution's `BronzeToSilver` reads that day can succeed silently, with an audit hash that
  does not match the rows loaded. So: never start a transform run while another execution is running, and never
  transform yesterday around the 06:00 Europe/Madrid schedule.
  An empty `dates` list or a non-boolean `transform` fails as `InvalidInput` (decided in #9); a non-list `dates`
  fails with `States.Runtime` in `CountDates`. Both send the alert.
  Execution timeout 2 h: split long backfills into several executions (rough guide, unverified: months of days
  without transform, a few weeks with it; revisit with real EMR times in #10). The `Map` discards its per-day results.
  Retries live in the state machine (the Lambda has async retries set to 0 and no DLQ): the CDK default retrier
  for Lambda service errors (fast: 2 s, x2, 6 retries), then a slow one for throttling and REE outages (30 s, x2,
  3 retries), decided in #9. Failure alerts: an EventBridge rule on
  FAILED / TIMED_OUT / ABORTED executions sends to the failure queue (a `Catch` cannot see timeouts or aborts).
  Run a backfill by hand: `aws stepfunctions start-execution --state-machine-arn <arn> --input '{"dates": [...]}'`.
- EMR Serverless (#10): `emr-7.14.0` (Spark 3.5.8 per the release page, unverified until the first run;
  `spark-jobs` compiles against 3.5.10), ARM64, no network configuration (no VPC, so no NAT),
  auto-start, auto-stop after 1 idle minute, maximum capacity 4 vCPU / 16 GB. Jobs: driver plus one executor,
  1 vCPU and 3 GB each (4 GB workers). No free tier: a demo day costs a few cents (unverified). Job logs stay in EMR
  managed storage (no CloudWatch). Iceberg 1.12.0 ships in the jar (ADR-004).
- Feature flags in `cdk.json`: only the `cdk init` recommended flags for the services in use (core, S3, IAM, Lambda,
  SNS subscriptions, CloudWatch actions, and from #9 Events and Step Functions), decided in #5. #10 (EMR Serverless
  L1, S3 assets) needed none: `cdk flags` lists no unconfigured flag for them. **When a story adds a service (Step Functions, EMR, ...),
  add its recommended flags before its first deploy**: list them with `cdk flags --unstable=flags`.
- Jars are reproducible (`project.build.outputTimestamp` in the parent pom, #10): an unchanged build gives the same
  asset hashes, so `cdk diff` only shows real changes and a deploy uploads nothing new.
- Tests: `assertions.Template` on the synthesized stacks, a dummy jar as the Lambda asset, and the `cdk.json` flags
  loaded into the test `App`. Needs Node.js (JSII).

Commands (from `infra/`, after `mvn -B package` at the root so the ingestion and Spark jobs jars exist):
- `cdk synth -c alertEmail=<email>`; `cdk diff -c alertEmail=<email>`
- Deploy order (every step is a deploy: ask the human first):
  1. `cdk deploy LakehouseBudget -c alertEmail=<email>`: `CliCredentialsStackSynthesizer`, no bootstrap needed,
     so the budget exists before any other deploy (decided in #5; a test checks it).
  2. `cdk bootstrap` once per account and region (the `CDKToolkit` stack: staging bucket for the Lambda and Spark jars).
  3. `cdk deploy Lakehouse -c alertEmail=<email>`.
  After the first deploy, confirm the SNS subscription email (budget emails need no confirmation, unverified).
  Then smoke-test the pipeline once (ask first; it calls REE and writes bronze): start an execution with `{}` and one
  with `{"dates": ["2025-10-26"]}`, and one with `{"dates": []}` that must fail as `InvalidInput` and send the email.
  This is the only check of the intrinsics (`States.StringToJson('[null]')`, `States.JsonMerge` with
  `$$.Execution.Input`, a null `date` reaching the Lambda) against the real service: `AslSimulator` only checks the
  definition against our reading of the spec (decided in #9).
- Demo run of the Spark jobs (ask first; EMR Serverless costs money): after the smoke test, start an execution
  with `{"dates": ["2026-10-25"], "transform": true}` (the 25-hour DST day of the `spark-jobs` test fixtures, so the
  local test results are the expected answer; decided in #10), then run it again. Both must succeed.
  After each run, check with Athena, and compare `local_hour` / `utc_offset_minutes` of the doubled hour 2 with the
  local result:
  - `gold.fact_demand_hourly` for `date_key = 20261025` has 100 rows (25 hours x 4 series; unverified: it assumes
    REE serves every series for every hour of that day, and the fact is never padded);
  - `dim_date` has 1 row with `hours_in_day = 25`, `dim_series` has 4 rows, and `silver.ree_demand` has 1200 rows
    for the day (300 x 4);
  - `SELECT count(*) FROM <table>.files` shows 1 data file per day in `silver.ree_demand` and
    `gold.fact_demand_hourly`. Locally, AQE coalesces the default 200 shuffle partitions into one file per day
    (measured in #10); if EMR writes more, set `spark.sql.shuffle.partitions` in `SPARK_SUBMIT_SIZES` (decided in #10).
  Idempotency means the same content, not only the same count. If both silver audit rows have the same
  `bronze_sha256`, the fact `VERSION AS OF` the two gold snapshots must match (`EXCEPT` empty both ways). The second
  gold audit row's `source_snapshot_id` must equal the second silver audit row's `snapshot_id` (`gold.md`,
  lineage). Then update the execution timeout guide above with the real job times. This first run is the only check of the unverified points: S3 and Glue reachable
  without a VPC, Iceberg's AWS SDK next to EMR's (ADR-004), and the job sizes.
  If the first job fails with AccessDenied on the Glue database `default` (EMR may back Spark's session catalog
  with Glue, unverified; the jobs only use the `lake` catalog), add
  `--conf spark.sql.catalogImplementation=in-memory` to `SPARK_SUBMIT_SIZES` and deploy again; do not grant the
  Spark role access to `default` (decided in #10).
  The job states send no `ClientToken`, like the Step Functions example for `startJobRun.sync`, although the
  StartJobRun API marks it required (Step Functions filling it in is unverified). If `BronzeToSilver` fails because
  `clientToken` is missing, add `"ClientToken.$": "States.UUID()"` to both job states (decided in #10).
- `AWS::Budgets::Budget` is assumed to deploy from any region (unverified: the CloudFormation page does not say).
