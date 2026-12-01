# Local emulation with Floci (spike #38)

Can [Floci](https://github.com/floci-io/floci) run this project locally with no AWS account? Tried on 2026-12-01
with **`floci/floci:2.6.0`** (released 2026-11-30, MIT, image digest
`sha256:8e4febf54c41f18b68d7970e81143fea68ed5f50c54688fae0f23a122587a7b5`) on Docker Desktop 28.3.0, macOS arm64.
It does not replace the real AWS demo run (#33).

## Result

| # | Question | Result | Evidence (summary) |
|---|---|---|---|
| 1 | Ingestion ITs on Floci | **Go** | 12/12 `IngestionHandlerLocalStackIT` pass, no assertion changed; 13.8 s vs 15.5 s on LocalStack 4.12 |
| 2 | CDK deploy of `Lakehouse` | **Partial** | `CREATE_COMPLETE` in 5 s, but 10 resources are stubs (Glue databases, Athena workgroup and saved queries); `LakehouseBudget` blocked by CDK validation |
| 3 | Pipeline on Floci | **Go** | Java 21 Lambda writes the REE file to bronze; `{"dates": []}` fails as `InvalidInput`, 1 message in the failure queue |
| 4 | Spark + Iceberg + Glue | **Go** (bronze read from disk) | Two `BronzeToSilverJob` runs: `silver.ree_demand` = 1200 rows; gold also runs twice (100 fact rows) |
| 5 | Query through Athena (DuckDB) | **Partial** | Iceberg tables read through Glue; 3 of 7 saved queries work, 4 fail on Trino-only features |

**Recommendation:** Floci is good enough for a local demo of ingestion → bronze → silver → gold and for the ITs.
It is not a faithful Athena: queries need Trino (or real Athena) to be checked. Follow-up stories, in order:
1. A `docker compose` local demo (Floci + the scripts below), with a Trino container for the saved queries.
   Done in #40: see [Run locally](../README.md#run-locally) and [Trino on Floci](#trino-on-floci-40) below.
2. Switch the ITs' default image to Floci only if `localstack/localstack:4.12` stops working (decided in #38: keep
   LocalStack as the default for now). Until then `-Pfloci` runs them on Floci; the switch is one property.

## How to reproduce

Docker must be running. Every command goes to Floci, never to AWS: `scripts/floci/env.sh` sets
`AWS_ENDPOINT_URL=http://localhost:4566`, dummy keys (`test`/`test`) and `/dev/null` as the AWS config and
credentials files, so a client that ignores the endpoint is rejected by AWS instead of using the real account.

```bash
scripts/floci/start.sh                                   # Floci on 127.0.0.1:4566, Docker socket (≈2 s)
B=$(scripts/floci/deploy.sh | tail -1)                   # mvn package, cdk bootstrap + deploy Lakehouse (≈44 s)
scripts/floci/run-pipeline.sh '{"dates": ["2026-10-25"]}'  # REE to bronze (AEMET fails, see criterion 3)
scripts/floci/run-pipeline.sh '{"dates": []}'              # InvalidInput (purges the failure queue first)
scripts/floci/run-spark-job.sh "$B" bronze-to-silver     # rebuilds the jar; run twice: still 1200 rows
scripts/floci/run-spark-job.sh "$B" silver-to-gold
scripts/floci/athena-query.sh "$B" "SELECT count(*) FROM silver.ree_demand"
mvn -B -pl ingestion -am verify -Pfloci                 # criterion 1 (floci.image in the parent pom)
```

The whole sequence above was run three times: once while exploring, then twice from a fresh Floci container with
the committed scripts (the last one with `-c emr=false`); all gave the same results.

## 1. Ingestion ITs on Floci: go

- Change: the IT declares the configured image a compatible substitute
  (`DockerImageName.asCompatibleSubstituteFor("localstack/localstack")`), so Testcontainers' `LocalStackContainer`
  accepts `floci/floci:2.6.0`. The readiness check worked without changes.
- `mvn -B -pl ingestion verify -Dlocalstack.image=floci/floci:2.6.0`: 12 tests, 0 failures, 13.76 s. Same run on
  `localstack/localstack:4.12`: 12 tests, 0 failures, 15.54 s. The Failsafe report shows
  `localstack.image=floci/floci:2.6.0`.
- Without Docker the IT is still skipped (`LocalStackItSkipsWithoutDockerTest`, unchanged). The default image stays
  LocalStack 4.12 (`LocalStackImageSubstituteTest.parentPomKeepsLocalStack412AsDefaultImage`); `floci.image` is
  pinned next to it in the parent `pom.xml`, and the `floci` profile of the ingestion pom sets
  `localstack.image=${floci.image}`, so `-Pfloci` runs the ITs on Floci without repeating the version.

## 2. CDK on Floci: partial

- `cdk bootstrap aws://000000000000/eu-north-1` works (the `CDKToolkit` stack and the assets bucket). Floci's
  STS answers account `000000000000`.
- `cdk deploy --all` stops before calling Floci: CDK's own synth-time validation rejects `AWS::Budgets::Budget`
  in eu-north-1, the same problem as #33 (fixed there by ADR-005, not merged yet). `cdk deploy Lakehouse
  --exclusively` deploys the lake without it.
- `Lakehouse` is deployed with `-c emr=false` (the flag of ADR-006, brought from the #33 branch into this one:
  decided in #38) and reaches `CREATE_COMPLETE` in 5 s, with the three jar assets (17.5, 16.5 and 117 MB)
  published; `deploy.sh` takes ≈47 s in all. No EMR resource is in the stack. The first runs of the spike used
  `main` without the flag, so with the EMR Serverless application: Floci created it too, also `CREATE_COMPLETE`.
- Floci **stubs** 10 resources (log: `Stubbing unsupported resource type ...: nothing is created for it`):

  | Type | Count | Effect |
  |---|---|---|
  | `AWS::Glue::Database` | 2 | `silver` and `gold` do not exist; `run-spark-job.sh` creates them with `aws glue create-database` |
  | `AWS::Athena::WorkGroup` | 1 | `athena-query.sh` uses the `primary` workgroup with an explicit output location |
  | `AWS::Athena::NamedQuery` | 7 | The saved queries are not stored; criterion 5 runs the `.sql` files directly |

- Created for real: S3 bucket and policy, both Lambdas (`java21`, `arm64`), IAM roles and policies, log groups,
  SQS queue and policy, SNS topic and subscription, CloudWatch alarm, EventBridge rule, Scheduler schedule, state
  machine. IAM policies are stored, not enforced (unverified: not tested with a denied
  call). The SNS email is not sent (no mail delivery in an emulator).
- Setting `FLOCI_SERVICES_CLOUDFORMATION_ALLOW_STUB_UNSUPPORTED_RESOURCE_TYPES=false` would fail the stack
  instead of stubbing (from Floci's docs, not tried).

## 3. Pipeline on Floci: go

- Floci pulls `public.ecr.aws/lambda/java:21` and runs the shaded ingestion jar in it (Docker socket mounted).
- `{"dates": ["2026-10-25"]}`: the `Ingest` Lambda call succeeds and writes
  `bronze/ree/demand-real-time/date=2026-10-25/demand-real-time.json` (111,058 bytes, 4 series × 300 values: the
  25-hour DST day) from the real REE API.
- The execution then fails at `IngestWeather`, as expected: the SSM parameter holds a dummy key and the real AEMET
  API answers 401. Execution history: 4 attempts (the slow retrier), then `ExecutionFailed` after ≈100 s, and the
  EventBridge rule puts 1 message in the failure queue. So Lambda → SSM SecureString → real HTTP call, retries and
  the failure path all work in Floci. With a real AEMET key the run would succeed (not tried: no key in the spike).
- `{"dates": []}`: `FAILED`, error `InvalidInput`, after purging the queue exactly 1 message in it.
- `{"dates": ["2026-10-25"], "transform": true}` on the stack without EMR: `FAILED`, error
  `TransformUnavailable` ("EMR Serverless is not deployed in this stack (-c emr=false)"), 1 message in the queue
  (ADR-006 behaviour, checked on Floci).

## 4. Spark + Iceberg + Glue on Floci: go

- New in `SparkSessions`: optional `LAKE_*` environment variables, mapped to the Iceberg AWS properties
  (`glue.endpoint`, `s3.endpoint`, `s3.path-style-access`, `client.region`, `s3.access-key-id`,
  `s3.secret-access-key`; names checked in the Iceberg 1.12.0 constants). Unset in AWS, so nothing changes there
  (`SparkSessionsCatalogOverridesTest`, 7 tests). A `LAKE_` prefix rather than the SDK's own `AWS_ENDPOINT_URL`
  so an override is never switched on by accident. `LAKE_GLUE_ENDPOINT` and `LAKE_S3_ENDPOINT` must be set together
  or the session fails (decided at review): with only one, data and table metadata would go to different backends; `run-spark-job.sh` unsets `AWS_ENDPOINT_URL` so only these
  variables point Iceberg at Floci.
- The job runs on the developer JDK (21) with the `-all` jar, Spark from the `provided` classpath and the test
  `--add-opens` flags, `spark.master=local[*]`.
- **Bronze is read from a local copy** (`aws s3 sync` from Floci S3): reading `s3://` through Hadoop needs S3A
  locally (`hadoop-aws`), which EMRFS provides on EMR. Not tried in the spike.
- `BronzeToSilverJob --date 2026-10-25 --catalog glue` twice, both exit 0. Iceberg snapshots of
  `silver.ree_demand` (read from the metadata file Glue points to): `append` +1200 (total 1200), then `overwrite`
  +1200 / −1200 (total 1200). `silver.load_audit`: 1 row per run. Athena check: 4 series × 300 rows, 25 distinct
  UTC hours (22:00Z on 24 Oct to 22:00Z on 25 Oct; 5-minute intervals from 22:00Z to 22:55Z).
- Lineage caveat: because bronze is read from the local copy, `silver.load_audit.bronze_path` holds a local
  `file://.../floci-spike/bronze/...` URI, not the `s3://<bucket>/bronze/...` key it holds in AWS, and
  `bronze_sha256` is the hash of the synced copy (expected to be byte-identical to the S3 object, unverified).
- `SilverToGoldJob` twice, both exit 0. Iceberg snapshots (from the metadata Glue points to):
  `gold.fact_demand_hourly` `append` +100 (total 100), then `overwrite` +100 / −100 (total 100); `dim_date`
  1 → 1 and `dim_series` 4 → 4 the same way. So 100 rows = 4 series × 25 hours, and the re-run adds no duplicates.
- DST in gold, checked with ad hoc DuckDB queries (the saved `timestamp_offset_check` needs Trino, section 5):
  `dim_date` for 2026-10-25 has `hours_in_day = 25`; the fact has 25 (`local_hour`, `utc_offset_minutes`) pairs
  for the day, each with 1 UTC hour, 4 rows and `interval_count` 12. Local hour 2 appears twice:
  `00:00Z` with offset 120 (CEST) and `01:00Z` with offset 60 (CET).
- Lesson: the first run used an `-all` jar built before the `SparkSessions` change, so Iceberg's Glue client
  ignored Floci and called the real Glue in eu-north-1. The request reached AWS Glue with the dummy key, so it was
  rejected ("The security token included in the request is invalid"); no real credentials were used. This is why
  `env.sh` replaces the AWS profile, and why `run-spark-job.sh` now always rebuilds the jar.

## 5. Query through Athena (DuckDB): partial

Floci runs Athena queries in a `floci/floci-duck:latest` sidecar (DuckDB) that reads the Iceberg tables through
Glue. Our saved queries (`infra/src/main/resources/athena/*.sql`) were sent unchanged:

| Query | Result | Reason |
|---|---|---|
| `weekday_vs_weekend` | Works | 1 day, 25 hours, average and peak real demand |
| `lineage_bronze_to_gold` | Works | Gold → silver → bronze snapshots and the bronze SHA-256; `bronze_path` is the local `file://` copy (section 4) |
| `create_view_demand_hourly_wide` | Statement succeeds, view lost | The view is not stored in Glue, so later queries cannot see it |
| `daily_profile` | Fails | Uses the view |
| `forecast_error_by_day` | Fails | Uses the view |
| `timestamp_offset_check` | Fails | `to_iso8601` is a Trino function; DuckDB has no such function |
| `files_per_partition` | Fails | Iceberg metadata tables (`"table$files"`) are Trino syntax |

"Works" means the query runs on Floci's DuckDB sidecar; it is not a check of Athena (Trino), which still happens
in the demo run (#33).

Ad hoc counts, filters and `GROUP BY` work. Floci's Athena is good for smoke checks, not for validating the SQL we
run in AWS: that needs Trino (follow-up) or the real demo (#33).

## Trino on Floci (#40)

`scripts/local/demo.sh` ([Run locally](../README.md#run-locally)) runs the same pipeline with `docker compose`:
Floci and `trinodb/trino:483`, whose Iceberg catalog is of type `glue` on Floci's Glue and S3
(`docker/trino/catalog/iceberg.properties`; property names from the Trino docs). Measured on 2026-12-01, same
machine as above, from a fresh compose stack:

- The ingestion Lambda reaches Floci from inside the compose network: Floci puts the containers it starts on it
  (`FLOCI_SERVICES_DOCKER_NETWORK`) and labels them `floci_namespace=lakehouse-local`
  (`FLOCI_DOCKER_RESOURCE_NAMESPACE`), which `down.sh` uses to remove them. Both keys were found in the Floci binary,
  not in its docs (unverified beyond this run).
- Cleanup, checked directly (decided at review): before `down.sh`, the Lambda container (listed by its image,
  `public.ecr.aws/lambda/java:21`) and Floci's ECR registry container carry `floci_namespace=lakehouse-local`, and
  so do Floci's two volumes (Lambda code, registry data). After `down.sh`: no container, volume or network named
  `lakehouse-local` is left. No DuckDB container appears: the demo queries through Trino, not Floci's Athena.
  `down.sh` stops Floci before removing them, so it cannot start a new one in between.
- **All 7 saved queries run unchanged on Trino** (2 of 7 on Floci's DuckDB, section 5), the view
  `gold.demand_hourly_wide` included: Trino stores it in Floci's Glue. `daily_profile` and `timestamp_offset_check`
  return 25 rows with local hour 2 twice (offset 120, then 60). `timestamp_offset_check` shows
  `timestamp(6) with time zone` and ISO strings ending in `Z`; `files_per_partition` shows 1 data file and
  0 delete files for the day.
- A second `demo.sh` on the same containers gives the same counts (silver 1200, gold 100, `hours_in_day` 25);
  `gold.fact_demand_hourly$snapshots` shows `append` +100, then `overwrite` +100 / −100.
- A whole run takes about 2 minutes with the images already pulled (2 min 19 s from a fresh compose stack,
  1 min 45 s on the same containers; deploy ≈40 s, each Spark job ≈30 s); the first run on a machine also pulls
  Floci, Trino (over 1 GB) and the Lambda Java 21 base image.

Trino 483 is not Athena: a query that runs here may still fail on Athena's engine version (#33 checks it).

With `AEMET_API_KEY` set, `demo.sh` stores the key in Floci's SSM and runs the `DailyPipeline` state machine
(REE, then AEMET for today in Spain minus 5) instead of invoking the Lambda: **unverified**, no key was available in
#40 (decided at review). Known rough edges, left until it can be tested: `run-pipeline.sh` waits up to 30 s for a
failure-queue message even on success; the report does not name the AEMET day; the key is passed as a command-line
argument, so it shows in the local process list while `aws ssm put-parameter` runs.

## Insights on Ollama and Trino (#42)

After gold, `demo.sh` runs the insights Lambda deployed to Floci with local adapters, chosen by environment
variables that `InsightsHandler` reads (`insights/CLAUDE.md`): `OLLAMA_BASE_URL` + `OLLAMA_MODEL_NAME` replace
Bedrock with `ollama/ollama:0.40.19` (compose service, CPU only), and `TRINO_JDBC_URL` replaces Athena with the
compose Trino over JDBC (`trino-jdbc` 483), running the same `GoldQuery` text. `demo.sh` sets them with
`aws lambda update-function-configuration`, which Floci applies (checked: the next invocation used them). CDK is
unchanged, so the AWS deploy stays Bedrock + Athena. Measured on 2026-12-01, same machine as above:

- The Lambda container reaches `ollama:11434` and `trino:8080` by service name on the compose network.
- `qwen2.5:1.5b` (986 MB download into the `ollama-models` volume, removed by `down.sh`): the invocation took 9 to
  24 s, Trino read included (24 s after a redeploy: cold Lambda and model load). A whole fresh run, model download included, took 2 min 47 s; a
  re-run on the same containers 1 min 20 s.
- Report: the summary text, `model_id` `qwen2.5:1.5b`, `unverified_numbers` and two facts recomputed in SQL from
  gold (same Trino and tables as the Lambda, so they check the Java arithmetic and the JSON, not the read path):
  `hours_in_day` against the number of complete `real` hours in `fact_demand_hourly` (`interval_count` 12, not
  `dim_date.hours_in_day`, which comes from the same `SpanishDay.hours()` as the summary), and
  `avg_real_demand_mw` against `avg(avg_demand_mw)`. On 2026-10-25: 25 = 25 and 25028.45 = 25028.45. A re-run
  overwrites the same `summary.json` key (one object under `insights/`).
- The 23-hour day, `demo.sh 2026-03-29` (decided in #42 review): silver 1104 rows (4 × 276), gold 92 (4 × 23),
  `hours_in_day` 23 = 23 complete hours, `avg_real_demand_mw` 26246.62 = 26246.62, no unverified numbers,
  invocation 11 s, 1 min 54 s in all.
- Quality is out of scope, and it shows: the 1.5B model called the average "a demand of 25,028 MW at 24:00 CET",
  and `NumberCheck` flagged `24` as unverified. The facts in the JSON are computed in Java and stay right
  (ADR-003); only the prose is weaker than a larger model's. `OLLAMA_MODEL=<tag> demo.sh` tries another model.

## Risks and notes

- Floci changes fast (2.4.0, 2.5.0, 2.6.0 in six weeks). `floci/floci` is pinned, but Floci itself pulls
  `floci/floci-duck:latest` and `public.ecr.aws/lambda/java:21` unpinned.
- The emulator needs the Docker socket, so it can start containers on the host. `start.sh` binds the port to
  127.0.0.1 only, because Floci's API takes any keys; never publish it on other interfaces.
- CDK printed nothing about the endpoint: `AWS_ENDPOINT_URL` is honoured by the CDK CLI 2.1149.0 (observed: stacks
  appear in Floci), but this is not in the CDK docs (unverified).
- Not tested: Spark on EMR Serverless in Floci (the stack has none; `transform: true` fails as `TransformUnavailable`), Bedrock (the insights Lambda runs on Ollama locally, #42), the Scheduler firing, IAM
  enforcement, S3A reads of bronze.
