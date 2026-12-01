# Demo run (#33)

First deploy of both stacks and the first end-to-end run of the pipeline in AWS, on the 25-hour DST day 2026-10-25
(twice), following the checklist in [`infra/CLAUDE.md`](../infra/CLAUDE.md). It turns the "(unverified)" points of
#5, #9, #10, #12, #13 and #26 into measured facts. No account id, email or region is recorded here.

Status: **in progress, waiting for the EMR Serverless quota** (2026-11-30). The Free plan project was reopened by AWS
support; it is bound to one region and an SCP denies the others. Everything below marked _pending_ is filled at the
run.

## Where we are (2026-11-30)
- Deployed: `CDKToolkit`, `LakehouseBudget` (custom resource, ADR-005) and `Lakehouse` with `-c emr=false`
  (ADR-006). The daily 06:00 Europe/Madrid schedule is live (ingestion only).
- Done: SNS subscription confirmed; smoke tests 4-6 passed, alert email received.
- Blocked: the EMR Serverless vCPU quota (`L-D05C8A75`) is 0; an increase to 17 was requested on 2026-11-30 and is
  `PENDING`. Check it with `aws service-quotas list-requested-service-quota-change-history --service-code
  emr-serverless`.

## Next steps
1. Before the next `cdk deploy Lakehouse`: create the AEMET key parameter (step 11). Since #35 (merged into this
   branch) the pipeline ends with `IngestWeather`; without the parameter every execution, the 06:00 schedule
   included, fails there and sends the alert. After the deploy, run the AEMET smoke check (step 12).
   When the quota is approved: `cdk deploy Lakehouse -c alertEmail=<email>` (without `-c emr=false`), which adds
   the EMR Serverless application and the Spark states. If it is refused, decide whether to move to the Paid plan.
2. Enable Bedrock model access for `bedrockModelId` in the console (step 7); check the EU inference profile is
   offered in the project's region, else pass `-c bedrockModelId=<id>`. Independent of the quota.
3. Transform runs 8 and 9 (`{"dates": ["2026-10-25"], "transform": true}`, twice), then
   `infra/scripts/demo-checks.sh checks 2026-10-25` and `saved-queries` (step 10); fill the tables below.
4. Check why the 2025-10-26 bronze file (25-hour day, 81 KiB) is smaller than a normal day's (104 KiB): silver must
   still get 300 rows per series.
5. Fill the cost table from Billing, set the status to done, and open the PR (AI-LOG with the human decisions:
   region forced by the project, budget custom resource, optional EMR, quota of 17 vCPU).

## Before the run (local, done)
| Check | Result |
|---|---|
| `mvn -B package` (ingestion, Spark jobs and insights jars) | OK |
| `cdk synth -c alertEmail=<email>` | OK, both stacks |
| `cdk flags --unstable=flags` | 58 unconfigured flags, none for a service in use (API Gateway, ECS, EKS, RDS, KMS, ...); nothing to add |
| Checks script | `infra/scripts/demo-checks.sh checks` and `saved-queries` (needs the AWS CLI and jq) |

## Steps
| # | Step | Result |
|---|---|---|
| 1 | `cdk bootstrap` (first since ADR-005) | OK, no SCP blocked it (default `AdministratorAccess` execution policy) |
| 2 | `cdk deploy LakehouseBudget` | OK, 48 s. `describe-budgets`: COST, MONTHLY, 1.0 USD; ACTUAL and FORECASTED > 100 %, one EMAIL subscriber each |
| 3 | `cdk deploy Lakehouse` (and SNS subscription confirmed) | OK with `-c emr=false` (ADR-006), 147 s; the stack in `ROLLBACK_COMPLETE` was replaced without manual steps. SNS subscription confirmed |
| 4 | Smoke test `{}` | SUCCEEDED in 6 s: `dates` defaulted to `[null]` (`States.StringToJson`), the Lambda resolved yesterday in Spain (2026-11-29), 104 KiB in bronze |
| 5 | Smoke test `{"dates": ["2025-10-26"]}` | SUCCEEDED in 1 s: `States.JsonMerge` kept the input dates; 81 KiB in bronze |
| 6 | Smoke test `{"dates": []}`: fails as `InvalidInput`, alert email received | FAILED as `InvalidInput`; 1 message in the failure queue; the alarm (`NumberOfMessagesSent` >= 1 in 5 min) went to ALARM a few minutes later and the email arrived |
| 7 | Bedrock model access for `bedrockModelId` | _pending_ |
| 8 | Transform run 1, `{"dates": ["2026-10-25"], "transform": true}` | _pending_ |
| 9 | Transform run 2, same input | _pending_ |
| 10 | Saved queries: `timestamp_offset_check`, view DDL, the others | _pending_ |
| 11 | AEMET key parameter (#35), before the next Lakehouse deploy: SecureString `/spain-energy-lakehouse/aemet-api-key` created by hand (`infra/CLAUDE.md`, deploy order step 3) | _pending_ |
| 12 | AEMET smoke check after that deploy: `{}` ends `EachDay` -> `IngestWeather` -> `Done` and writes `bronze/aemet/climatology-daily/date=<today in Spain - 5>/` (first real check of the SSM read without `kms:Decrypt` and of AEMET from Lambda) | _pending_ |

## Measured results
| Check | Expected | Run 1 | Run 2 |
|---|---|---|---|
| `gold.fact_demand_hourly` rows, `date_key = 20261025` | 100 | _pending_ | _pending_ |
| `dim_date` row, `hours_in_day` | 1, 25 | _pending_ | _pending_ |
| `dim_series` rows | 4 | _pending_ | _pending_ |
| `silver.ree_demand` rows for the day | 1200 | _pending_ | _pending_ |
| Local hour 2: offsets | 120 then 60 | _pending_ | _pending_ |
| Data files per day, silver / fact | 1 / 1 | _pending_ | _pending_ |
| Lineage: gold `source_snapshot_id` = silver `snapshot_id` | true | _pending_ | _pending_ |
| Same `bronze_sha256` in both silver loads | 1 distinct hash | | _pending_ |
| Fact `EXCEPT` both ways between the two gold snapshots | 0 / 0 | | _pending_ |
| `summary.json`: `facts.hours_in_day`, `LastModified` | 25, newer on run 2 | _pending_ | _pending_ |
| `unverified_numbers` | empty | _pending_ | _pending_ |
| `daily_profile` | 25 rows, hour 2 twice | _pending_ | |

## Unverified points resolved
| Point (where) | Measured |
|---|---|
| EMR `emr-7.14.0` Spark version (`infra/CLAUDE.md`) | _pending_ |
| `BronzeToSilver` / `SilverToGold` duration and billed vCPU-hours / GB-hours | _pending_ |
| S3 and Glue reachable without a VPC; Iceberg's AWS SDK next to EMR's (ADR-004) | _pending_ |
| `ClientToken` filled in by Step Functions (#10) | _pending_ |
| Glue `default` database access from the session catalog (#10) | _pending_ |
| Insights IAM set for Athena and Iceberg (#26) | _pending_ |
| Athena type of `hour_start_utc` (`timestamp_offset_check`, `gold.md`) | _pending_ |
| `CREATE VIEW` with that type (#13) | _pending_ |
| `$files` has a `content` column (`files_per_partition`) | _pending_ |
| Bedrock access, model id / inference profile and price (ADR-003) | _pending_ |
| `AWS::Budgets::Budget` deploys from the stack region (#5) | No: the type does not exist in the project's region (ADR-005) |
| `budgets:ModifyBudget` is enough for the custom resource (ADR-005) | Yes for `CreateBudget` (Update and Delete not run yet) |
| Budget emails need no confirmation (#5) | _pending_ (no budget email sent yet) |

## Cost
EMR Serverless ARM prices in the project's region, from the AWS Price List bulk file (`ElasticMapReduce`,
published 2026-11-25): 0.04628 USD per vCPU-hour, 0.005096 USD per GB-hour. Estimate per job (driver + 1 executor,
1 vCPU / 4 GB each, ~5 min): ~0.011 USD; the whole demo (2 runs x 2 jobs) ~0.05 USD; worst case, every job hitting
its 30 min timeout, ~0.27 USD. Credits cover it on the Free plan.

| Item | Cost |
|---|---|
| EMR Serverless (2 runs x 2 jobs) | _pending_ |
| Bedrock (2 summaries) | _pending_ |
| Athena, S3, Lambda, Step Functions | _pending_ |
| Total so far (Billing, credits excluded) | _pending_ |

## Issues hit and fixes
| Issue | Fix |
|---|---|
| `cdk diff LakehouseBudget` fails CloudFormation validation: `AWS::Budgets::Budget` does not exist in the project's region, and the SCP denies `cloudformation:DescribeType` in every other region | Budget created through the Budgets API from an `AwsCustomResource` (ADR-005); bootstrap now comes before the budget |
| `cdk deploy Lakehouse` rolled back: EMR Serverless application refused, "exceeded the maximum concurrent vCPUs per account service quota"; `L-D05C8A75` (and the flex quota) is 0 on this Free plan account | Deployed with `-c emr=false` (ADR-006). A quota request for 4 vCPU was refused (the value must be above the default quota, 16); 17 vCPU requested on 2026-11-30, PENDING |
