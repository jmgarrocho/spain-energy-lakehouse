# infra (AWS CDK, Java 21)

Two stacks, built by `LakehouseApp`:
- `LakehouseBudget`: monthly 1 USD cost budget, email on actual or forecasted spend over 100 %. A `Custom::CostBudget`
  (`AwsCustomResource` calling the global Budgets API: `CreateBudget` / `UpdateBudget` / `DeleteBudget`, IAM
  `budgets:ModifyBudget` on that budget only, log group 7 days), not `AWS::Budgets::Budget`: CloudFormation does
  not offer that type in the project's region and the account's SCP denies every other region (ADR-005, #33).
  `UpdateBudget` does not touch the notifications: to change `alertEmail`, delete the stack and deploy it again.
- `Lakehouse` (depends on the budget stack, so `cdk deploy --all` creates the budget first): S3 lake bucket
  (`bronze/`, `silver/`, `gold/`), Glue databases `silver` and `gold`, ingestion Lambda (REE and AEMET), the `DailyPipeline`
  state machine, the Spark jobs (`SparkJobs`: EMR Serverless application, the `spark-jobs` `-all` jar as an S3 asset,
  `SparkJobRole`), the insights Lambda and the Athena workgroup `lakehouse` (#26), daily EventBridge Scheduler
  schedule, SQS failure queue, alarm and SNS email topic.

Rules:
- Required context `alertEmail` (`-c alertEmail=<email>`); never commit it, an account id or a region.
  Optional `ingestionJar` / `sparkJobsJar` / `insightsJar`: default to the jars `mvn -B package` builds for the
  project version. Optional `bedrockModelId` (default `eu.anthropic.claude-haiku-4-5-20251001-v1:0`, the EU Claude
  Haiku 4.5 inference profile; unverified until the demo run). It must be a model id or a system inference profile
  id: an ARN or a value with `/` fails synth (decided in #26).
  Optional `emr` (default `true`): `-c emr=false` leaves out the EMR Serverless application, for an account whose
  EMR Serverless vCPU quota (`L-D05C8A75`) is 0; a `transform: true` request then fails as `TransformUnavailable`
  and the state machine gets no EMR permissions (ADR-006, decided in #33).
  Optional `aemetApiKeyParameter` (default `/spain-energy-lakehouse/aemet-api-key`): the name of the SSM
  SecureString with the AEMET key (#35). A name Parameter Store would refuse (characters outside `a-zA-Z0-9_.-/`,
  a hierarchy without a leading `/`, more than 15 levels or 900 characters, an `aws`/`ssm` prefix, an ARN) fails synth.
  Account and region come from the CLI profile (`CDK_DEFAULT_ACCOUNT`, `CDK_DEFAULT_REGION`).
- Cost: no VPC on Lambdas, every log group `RetentionDays.ONE_WEEK`, no Glue jobs, no MWAA. Tests enforce the first two.
- IAM: explicit `PolicyStatement`s, no `grantReadWrite`-style helpers that add extra actions; the Spark role never
  gets `glue:CreateDatabase`/`DeleteDatabase` (CDK owns the databases, decided in #6).
- AEMET key (#35): the ingestion Lambda gets `AEMET_API_KEY_PARAMETER` (the parameter name, never the key) and
  `ssm:GetParameter` on that one parameter ARN only (`arn:<partition>:ssm:<region>:<account>:parameter/<name without
  the leading slash>`). No `kms:Decrypt`: the SecureString uses the AWS managed key `aws/ssm`, which "has Decrypt
  permission for all IAM principals within the AWS account" (Parameter Store access docs). A customer managed key
  would need `kms:Decrypt` on that key. CloudFormation cannot create a SecureString, so the parameter is created by
  hand before the deploy (deploy order below); CDK only references its name, so a deploy without it succeeds and
  every execution then fails at `IngestWeather`.
- The bucket and both Glue databases are `RETAIN`: after deleting the stack, delete the databases by hand (or
  `cdk import` them) before deploying again (decided in #5).
- `DailyPipeline` (#9): Standard state machine started by the schedule with `{}`. Optional input
  `{"dates": ["YYYY-MM-DD", ...], "transform": true}`; days run one at a time (`MaxConcurrency` 1, decided in #7).
  `transform` defaults to false (EMR Serverless only for demo runs). With `transform: true` each day runs
  `BronzeToSilver` then `SilverToGold` (`startJobRun.sync`, #10) for the date the ingestion resolved; a failed or
  timed-out job run (`ExecutionTimeoutMinutes` 30) fails the execution and sends the alert, with no retry.
  Then `Insights` (#26) invokes the insights Lambda with `{"date": <the date the ingestion resolved>}`, so every gold
  run re-writes the day's summary (it stores no gold snapshot, decided in #12). Days without `transform` (the daily
  schedule) never run it: gold was not refreshed. Retries: the CDK default retrier for Lambda service errors and the
  slow one for `Lambda.TooManyRequestsException` only; a handler exception (incomplete day, Athena, Bedrock) fails
  the execution and sends the alert.
  To redo only the summary after such a failure (e.g. Bedrock throttling once both Spark jobs have run), do not re-run
  the day with `transform`: invoke the insights Lambda alone (ask first; it is an `aws` command and calls Bedrock):
  `aws lambda invoke --function-name <InsightsFunction name> --payload '{"date": "YYYY-MM-DD"}'
  --cli-binary-format raw-in-base64-out out.json`. It is idempotent: same date, same key, only the Bedrock call is
  billed (decided in #26).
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
  `IngestWeather` (#35): after every day of the `Map` succeeds, the execution invokes the ingestion Lambda once with
  exactly `{"source": "aemet"}` (no date: today in Spain minus 5, the newest day AEMET has published, #4), whatever
  the input, demo and backfill runs included. Same retriers as `Ingest` (AEMET 429 and 5xx are
  `SourceUnavailableException`; SSM errors are not retried, #4). After REE on purpose: an AEMET failure never blocks
  REE or the Spark jobs, it fails the execution afterwards and sends the same alert. No `transform` for weather yet.
  A pipeline step, not a second schedule: a schedule invokes the Lambda asynchronously (unverified), and with async
  retries 0 and no destination a failure would go unnoticed. Never make the Lambda the direct target of an
  EventBridge rule either (`source` clash, #4). Each invocation runs one source, so the 120 s timeout covers SSM
  (at most 10 s) + 2 x 30 s + S3.
  The next run ingests the next day, so a day missed by a failed run (AEMET down, or REE failing first) is not
  picked up again: ingest it alone (ask first; it is an `aws` command and calls AEMET):
  `aws lambda invoke --function-name <IngestionFunction name> --payload '{"source": "aemet", "date": "YYYY-MM-DD"}'
  --cli-binary-format raw-in-base64-out out.json`. Same date, same key: idempotent. A date newer than today in Spain
  minus 5 fails before any call.
  Run a backfill by hand: `aws stepfunctions start-execution --state-machine-arn <arn> --input '{"dates": [...]}'`.
- EMR Serverless (#10): `emr-7.14.0` (Spark 3.5.8 per the release page, unverified until the first run;
  `spark-jobs` compiles against 3.5.10), ARM64, no network configuration (no VPC, so no NAT),
  auto-start, auto-stop after 1 idle minute, maximum capacity 4 vCPU / 16 GB. Jobs: driver plus one executor,
  1 vCPU and 3 GB each (4 GB workers). No free tier: a demo day costs a few cents (unverified). Job logs stay in EMR
  managed storage (no CloudWatch). Iceberg 1.12.0 ships in the jar (ADR-004).
- Insights (#26): `InsightsFunction`, Java 21, ARM64, no VPC, 512 MB, 3 min timeout (~60 s Athena + ~60 s Bedrock
  worst case, #12), async retries 0, `InsightsLogs` 7 days. Env `BUCKET_NAME`, `ATHENA_WORKGROUP` and
  `BEDROCK_MODEL_ID`; no `ATHENA_OUTPUT_LOCATION`. IAM: the four Athena query actions on the workgroup, Glue
  `GetDatabase`/`GetTable` on `gold` only, S3 `GetObject` on `gold/*`, read/write on `athena-results/*`,
  `ListBucket` on those two prefixes, `GetBucketLocation`, `PutObject` on `insights/daily_summary/*`, and
  `bedrock:InvokeModel` on the inference profile in the stack region plus its foundation model in any region (the
  profile routes across EU regions); a plain model id gets only the foundation model in the stack region. The
  Athena/Iceberg permission set is unverified until the demo run: an AccessDenied names the missing action. Left out
  on purpose: `s3:ListMultipartUploadParts` and `s3:ListBucketMultipartUploads` (in the AWS example; a one-day result
  is never multipart). Add them if an AccessDenied names them, or in #13 for large results (decided in #26).
- Athena workgroup `lakehouse` (#26): settings enforced, results in `s3://<bucket>/athena-results/` (SSE-S3,
  expired after 7 days by a bucket lifecycle rule), 1 GB scanned per query at most, no CloudWatch metrics,
  `RecursiveDeleteOption` so a stack deletion removes it with its query history. #13 runs its queries here.
- Athena example queries (#13): one saved query (`AWS::Athena::NamedQuery`, free) per `.sql` file in
  `src/main/resources/athena/`, in workgroup `lakehouse` and database `gold`; name = file name, description = the
  file's first `--` line. `AthenaQueries` lists the folder (from `target/classes` only, not from a jar: decided in
  #13), so adding or removing a file needs no code change; a non-`.sql` file, an empty file or a missing
  description fails synth; hidden files (`.DS_Store`) are skipped (decided in #13). Every query that reads the fact
  or the view filters on `date_key` (partition pruning; a test checks it); only lineage and `$files` do not. The SQL is only
  checked as text: it first runs at the demo run (unverified until then).
  `create_view_demand_hourly_wide` creates the view `gold.demand_hourly_wide` (`docs/model/gold.md`). It is not
  managed by CDK: run that saved query once by hand after the first gold run (console, your own credentials: an
  Athena view is a table in the Glue `gold` database). `daily_profile` and `forecast_error_by_day` need it. The
  `gold` database is `RETAIN`, so the view survives a stack deletion: `DROP VIEW gold.demand_hourly_wide` before
  deleting the database by hand. Re-run the DDL after changing it (it is `CREATE OR REPLACE`).
- Feature flags in `cdk.json`: only the `cdk init` recommended flags for the services in use (core, S3, IAM, Lambda,
  SNS subscriptions, CloudWatch actions, and from #9 Events and Step Functions), decided in #5. #10 (EMR Serverless
  L1, S3 assets) and #26 (Athena L1) needed none: `cdk flags` lists no unconfigured flag for them. **When a story adds a service (Step Functions, EMR, ...),
  add its recommended flags before its first deploy**: list them with `cdk flags --unstable=flags`.
- Jars are reproducible (`project.build.outputTimestamp` in the parent pom, #10): an unchanged build gives the same
  asset hashes, so `cdk diff` only shows real changes and a deploy uploads nothing new.
- Tests: `assertions.Template` on the synthesized stacks, a dummy jar as the Lambda asset, and the `cdk.json` flags
  loaded into the test `App`. Needs Node.js (JSII).

Commands (from `infra/`, after `mvn -B package` at the root so the ingestion, Spark jobs and insights jars exist):
- `cdk synth -c alertEmail=<email>`; `cdk diff -c alertEmail=<email>`
- Deploy order (every step is a deploy: ask the human first):
  1. `cdk bootstrap` once per account and region (the `CDKToolkit` stack: staging bucket for the Lambda and Spark
     jars). It now comes first: the budget's custom resource has a Lambda asset (ADR-005, #33; was budget first in #5).
  2. `cdk deploy LakehouseBudget -c alertEmail=<email>`, before any lakehouse resource.
  3. Create the AEMET key parameter once (#35; ask first, it is an `aws` command; free on the standard tier):
     `aws ssm put-parameter --name /spain-energy-lakehouse/aemet-api-key --type SecureString --value <key>`
     with the key from AEMET OpenData. Do not paste the key into the chat or a file in the repo; type it in your
     own terminal (it ends up in the shell history: clear it, or use `--value file://<path outside the repo>`).
     To rotate it, add `--overwrite`; the Lambda caches the key per container, so then update its configuration
     or wait for a cold start (#4).
  4. `cdk deploy Lakehouse -c alertEmail=<email>`.
  After the first deploy, confirm the SNS subscription email (budget emails need no confirmation, unverified).
  Then smoke-test the pipeline once (ask first; it calls REE and AEMET and writes bronze): start an execution with
  `{}` and one with `{"dates": ["2025-10-26"]}` (both must also write `bronze/aemet/.../date=<today in Spain - 5>/`),
  and one with `{"dates": []}` that must fail as `InvalidInput` and send the email.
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
  - `SELECT count(*) FROM <table>.files` (Spark) shows 1 data file per day in `silver.ree_demand` and
    `gold.fact_demand_hourly`; in Athena, the saved query `files_per_partition` shows it for the fact. Locally,
    AQE coalesces the default 200 shuffle partitions into one file per day (measured in #10); if EMR writes more, set `spark.sql.shuffle.partitions` in `SPARK_SUBMIT_SIZES` (decided in #10).
  Idempotency means the same content, not only the same count. If both silver audit rows have the same
  `bronze_sha256`, the fact `VERSION AS OF` the two gold snapshots must match (`EXCEPT` empty both ways). The second
  gold audit row's `source_snapshot_id` must equal the second silver audit row's `snapshot_id` (`gold.md`,
  lineage). Then update the execution timeout guide above with the real job times. This first run is the only check of the unverified points: S3 and Glue reachable
  without a VPC, Iceberg's AWS SDK next to EMR's (ADR-004), and the job sizes.
  Before this run, enable Bedrock model access for the model of `bedrockModelId` once in the account (console;
  Anthropic models may ask for a use-case form, unverified). After each run, check that
  `insights/daily_summary/local_date=2026-10-25/summary.json` exists with `facts.hours_in_day = 25` and that the
  second run replaced it (same key, a newer `LastModified`); read the `Insights` log for `unverified_numbers`
  warnings and the `to_iso8601` offset check of `insights/CLAUDE.md` (saved query `timestamp_offset_check`).
  Then run the saved query `create_view_demand_hourly_wide` once, and every other saved query: `daily_profile` must
  return 25 rows with hour 2 twice (offsets 120 then 60). A syntax or type error there is fixed in the `.sql` file
  and deployed again (#13). Run `timestamp_offset_check` before the view DDL: its `athena_type` shows the real type
  of `hour_start_utc`. If `CREATE VIEW` fails on that type (a view is a Glue table with Hive types, and a
  `timestamp with time zone` column may be refused, unverified), select `CAST(f.hour_start_utc AS timestamp(3)) AS
  hour_start_utc` in the view (UTC wall time, same column name), in the `SELECT` and the `GROUP BY`, and deploy
  again (decided in #13).
  If the first job fails with AccessDenied on the Glue database `default` (EMR may back Spark's session catalog
  with Glue, unverified; the jobs only use the `lake` catalog), add
  `--conf spark.sql.catalogImplementation=in-memory` to `SPARK_SUBMIT_SIZES` and deploy again; do not grant the
  Spark role access to `default` (decided in #10).
  The job states send no `ClientToken`, like the Step Functions example for `startJobRun.sync`, although the
  StartJobRun API marks it required (Step Functions filling it in is unverified). If `BronzeToSilver` fails because
  `clientToken` is missing, add `"ClientToken.$": "States.UUID()"` to both job states (decided in #10).
- Demo-run checks (#33): `infra/scripts/demo-checks.sh checks [YYYY-MM-DD]` runs every check above (row counts,
  doubled hour 2, files per day, audit, lineage, `VERSION AS OF` + `EXCEPT`, summary, EMR job times, Insights log);
  `saved-queries` runs the saved queries in the checklist order. Needs the AWS CLI and jq; it is an `aws` command,
  so ask first. Results go to `docs/demo-run.md`.
- `AWS::Budgets::Budget` does not exist in every region: in the project's region `cdk diff` fails CloudFormation validation
  (`TypeNotFoundException`, measured in #33). Hence the custom resource (ADR-005).
