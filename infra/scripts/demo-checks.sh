#!/usr/bin/env bash
# Demo-run checks of the deployed pipeline (#33): what `infra/CLAUDE.md` asks to verify after each transform run.
#
# Usage (from the repo root, with an AWS CLI profile for the account and region of the `Lakehouse` stack):
#   AWS_PROFILE=<profile> infra/scripts/demo-checks.sh checks [YYYY-MM-DD]          # default 2026-10-25
#   AWS_PROFILE=<profile> infra/scripts/demo-checks.sh saved-queries [YYYY-MM-DD]
#
# `checks` only reads: Athena SELECTs in the `lakehouse` workgroup (each scans a few KB; Athena bills a 10 MB
# minimum per query, https://aws.amazon.com/athena/pricing/), S3 head/get of the day's summary, EMR Serverless job
# run details and the Insights log. `saved-queries` runs the saved queries of #13 in the order the checklist asks:
# `timestamp_offset_check`, then `create_view_demand_hourly_wide` (creates or replaces the view), then the others.
# Every run is an `aws` command against a real account: ask the human first (CLAUDE.md).
# Needs: aws CLI v2, jq.
set -euo pipefail

STACK="Lakehouse"
WORKGROUP="lakehouse"
MODE="${1:-}"
DAY="${2:-2026-10-25}"

if [[ ! "$DAY" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]]; then
  echo "Date must be YYYY-MM-DD, got: $DAY" >&2
  exit 2
fi
DATE_KEY="${DAY//-/}"

# Physical id of the only resource of a type in the stack whose logical id contains a pattern.
resource() {
  local type="$1" pattern="$2"
  aws cloudformation list-stack-resources --stack-name "$STACK" \
    --query "StackResourceSummaries[?ResourceType=='$type' && contains(LogicalResourceId, '$pattern')].PhysicalResourceId | [0]" \
    --output text
}

# Runs one Athena query (database `gold` by default), waits for it and prints the rows tab-separated, header
# first. Statistics go to stderr, so `$(athena ...)` captures only the rows.
athena() {
  local sql="$1" id state="QUEUED" reason
  id=$(aws athena start-query-execution --work-group "$WORKGROUP" --query-execution-context Database=gold \
    --query-string "$sql" --query QueryExecutionId --output text)
  for _ in $(seq 1 60); do
    state=$(aws athena get-query-execution --query-execution-id "$id" \
      --query QueryExecution.Status.State --output text)
    case "$state" in
      SUCCEEDED) break ;;
      FAILED | CANCELLED)
        reason=$(aws athena get-query-execution --query-execution-id "$id" \
          --query QueryExecution.Status.StateChangeReason --output text)
        echo "  Athena query $id $state: $reason" >&2
        return 1 ;;
    esac
    sleep 2
  done
  if [[ "$state" != "SUCCEEDED" ]]; then
    echo "  Athena query $id still $state after 120 s" >&2
    return 1
  fi
  aws athena get-query-results --query-execution-id "$id" --output json \
    | jq -r '.ResultSet.Rows[] | [.Data[] | .VarCharValue // ""] | @tsv'
  aws athena get-query-execution --query-execution-id "$id" \
    --query 'QueryExecution.Statistics.[DataScannedInBytes, EngineExecutionTimeInMillis]' --output text \
    | awk '{print "  (scanned " $1 " bytes, engine " $2 " ms)"}' >&2
}

section() { printf '\n== %s ==\n' "$1"; }

checks() {
  section "Row counts for $DAY (expected: fact 100, dim_date 1 with hours_in_day 25, dim_series 4, silver 1200)"
  athena "SELECT count(*) AS fact_rows FROM gold.fact_demand_hourly WHERE date_key = $DATE_KEY"
  athena "SELECT date_key, calendar_date, hours_in_day FROM gold.dim_date WHERE date_key = $DATE_KEY"
  athena "SELECT count(*) AS series FROM gold.dim_series"
  athena "SELECT count(*) AS silver_rows FROM silver.ree_demand WHERE local_date = DATE '$DAY'"

  section "Doubled local hour 2 (expected on the October DST day: offsets 120 then 60, 4 series each)"
  athena "SELECT local_hour, utc_offset_minutes, min(hour_start_utc) AS hour_start_utc, count(*) AS series
          FROM gold.fact_demand_hourly WHERE date_key = $DATE_KEY AND local_hour = 2
          GROUP BY local_hour, utc_offset_minutes ORDER BY hour_start_utc"

  section "Files per partition (expected: 1 data file per day in silver and in the fact)"
  athena 'SELECT "partition", count_if(content = 0) AS data_files, count_if(content <> 0) AS delete_files
          FROM "silver"."ree_demand$files" GROUP BY "partition"'
  athena 'SELECT "partition", count_if(content = 0) AS data_files, count_if(content <> 0) AS delete_files
          FROM "gold"."fact_demand_hourly$files" GROUP BY "partition"'

  section "Load audit for $DAY (one silver and one gold row per run)"
  athena "SELECT table_name, loaded_at_utc, bronze_sha256, source_snapshot_id, rows_written, snapshot_id
          FROM silver.load_audit WHERE local_date = DATE '$DAY' ORDER BY loaded_at_utc"

  section "Lineage: the latest gold load must read the latest silver snapshot (expected: lineage_ok = true)"
  athena "SELECT
            (SELECT source_snapshot_id FROM silver.load_audit
              WHERE table_name = 'gold.fact_demand_hourly' AND local_date = DATE '$DAY'
              ORDER BY loaded_at_utc DESC LIMIT 1)
          = (SELECT snapshot_id FROM silver.load_audit
              WHERE table_name = 'silver.ree_demand' AND local_date = DATE '$DAY'
              ORDER BY loaded_at_utc DESC LIMIT 1) AS lineage_ok"

  section "Idempotency: same bronze in the last two silver loads, same fact content in the last two gold snapshots"
  athena "SELECT count(DISTINCT bronze_sha256) AS distinct_bronze_hashes FROM (
            SELECT bronze_sha256 FROM silver.load_audit
            WHERE table_name = 'silver.ree_demand' AND local_date = DATE '$DAY'
            ORDER BY loaded_at_utc DESC LIMIT 2)"
  local snaps first second
  snaps=$(athena "SELECT snapshot_id FROM silver.load_audit
                  WHERE table_name = 'gold.fact_demand_hourly' AND local_date = DATE '$DAY'
                  ORDER BY loaded_at_utc DESC LIMIT 2" | sed -n "2,3p")
  second=$(sed -n 1p <<<"$snaps")
  first=$(sed -n 2p <<<"$snaps")
  if [[ -z "$first" || -z "$second" ]]; then
    echo "  Fewer than two gold loads for $DAY: run the transform twice first."
  else
    echo "  Gold snapshots: first $first, second $second (expected: both EXCEPT counts 0 when distinct_bronze_hashes = 1)"
    athena "SELECT count(*) AS only_in_first FROM (
              SELECT * FROM gold.fact_demand_hourly FOR VERSION AS OF $first WHERE date_key = $DATE_KEY
              EXCEPT
              SELECT * FROM gold.fact_demand_hourly FOR VERSION AS OF $second WHERE date_key = $DATE_KEY)"
    athena "SELECT count(*) AS only_in_second FROM (
              SELECT * FROM gold.fact_demand_hourly FOR VERSION AS OF $second WHERE date_key = $DATE_KEY
              EXCEPT
              SELECT * FROM gold.fact_demand_hourly FOR VERSION AS OF $first WHERE date_key = $DATE_KEY)"
  fi

  section "Daily summary (expected: facts.hours_in_day = 25; a newer LastModified after the second run)"
  local bucket key
  bucket=$(resource "AWS::S3::Bucket" "")
  key="insights/daily_summary/local_date=$DAY/summary.json"
  aws s3api head-object --bucket "$bucket" --key "$key" --query '{LastModified: LastModified, Bytes: ContentLength}' --output text
  aws s3 cp "s3://$bucket/$key" - | jq '{local_date, hours_in_day: .facts.hours_in_day, unverified_numbers, summary}'

  section "EMR Serverless job runs (release, state, duration, billed vCPU-hours / memory GB-hours)"
  local app
  app=$(resource "AWS::EMRServerless::Application" "")
  aws emr-serverless get-application --application-id "$app" --query 'application.releaseLabel' --output text
  for run in $(aws emr-serverless list-job-runs --application-id "$app" --max-results 10 \
      --query 'jobRuns[].id' --output text); do
    aws emr-serverless get-job-run --application-id "$app" --job-run-id "$run" \
      --query 'jobRun.[name, state, createdAt, totalExecutionDurationSeconds, billedResourceUtilization.vCPUHour, billedResourceUtilization.memoryGBHour]' \
      --output text
  done

  section "Insights log: unverified_numbers warnings (last 2 days)"
  local logs since
  logs=$(resource "AWS::Logs::LogGroup" "Insights")
  since=$(( ($(date +%s) - 2 * 86400) * 1000 ))
  aws logs filter-log-events --log-group-name "$logs" --start-time "$since" \
    --filter-pattern '"unverified_numbers"' --query 'events[].message' --output text || true
}

# Saved query text by name, from the workgroup (the names are the .sql file names of #13).
saved_query() {
  local name="$1" id
  for id in $(aws athena list-named-queries --work-group "$WORKGROUP" --query 'NamedQueryIds' --output text); do
    if [[ "$(aws athena get-named-query --named-query-id "$id" --query 'NamedQuery.Name' --output text)" == "$name" ]]; then
      aws athena get-named-query --named-query-id "$id" --query 'NamedQuery.QueryString' --output text
      return 0
    fi
  done
  echo "Saved query $name not found in workgroup $WORKGROUP" >&2
  return 1
}

saved_queries() {
  local name sql others
  others=$(ls "$(dirname "$0")/../src/main/resources/athena" | sed -n 's/\.sql$//p' \
    | grep -v -x -e timestamp_offset_check -e create_view_demand_hourly_wide)
  for name in timestamp_offset_check create_view_demand_hourly_wide $others; do
    section "Saved query $name"
    sql=$(saved_query "$name")
    # The saved queries use the demo day of #13; another day is substituted in their date_key literals.
    athena "${sql//20261025/$DATE_KEY}" || echo "  -> $name failed: fix the .sql file, test, deploy again (#13)"
  done
}

case "$MODE" in
  checks) checks ;;
  saved-queries) saved_queries ;;
  *)
    echo "Usage: $0 checks|saved-queries [YYYY-MM-DD]" >&2
    exit 2 ;;
esac
