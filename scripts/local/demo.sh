#!/usr/bin/env bash
# Local demo (#40): the whole lakehouse on one machine, no AWS account. Floci emulates AWS and Trino (the engine
# behind Athena) runs the saved Athena queries. Usage: scripts/local/demo.sh [date]   (default 2026-10-25, the
# 25-hour DST day). Run it again on the same containers to check idempotency; remove everything with down.sh.
# Without AEMET_API_KEY, REE is ingested by invoking the ingestion Lambda directly and AEMET is skipped; with it, the
# key goes to Floci's SSM and the whole DailyPipeline state machine runs (REE, then AEMET).
set -euo pipefail
DATE="${1:-2026-10-25}"
# The date goes into SQL and JSON: check its format before anything starts (decided in #40).
[[ $DATE =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] || { echo "usage: demo.sh [YYYY-MM-DD] (got '$DATE')" >&2; exit 2; }
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
. "$ROOT/scripts/local/lib.sh"
REPORT="$ROOT/target/local-demo/report.md"
REPORT_DIR="$(dirname "$REPORT")"
# Clear the previous run first, so a run that fails half-way never leaves an older report saying OK.
rm -rf "$REPORT_DIR"
mkdir -p "$REPORT_DIR"
echo "# Local demo report: run started $(date -u +%Y-%m-%dT%H:%M:%SZ), incomplete" >"$REPORT"

# The #38 spike's Floci (scripts/floci/start.sh) holds port 4566; it is not this demo's, so name it, never remove it.
if [ -n "$(docker ps -q --filter name=^floci$)" ]; then
  echo "A 'floci' container from scripts/floci/start.sh (#38) holds port 4566. Remove it first: docker rm -f floci" >&2
  exit 1
fi
echo "== Starting Floci ($FLOCI_IMAGE) and Trino"
docker compose -f "$ROOT/docker-compose.yml" up -d --wait
# Every aws/cdk command below goes to Floci: dummy keys, the AWS config and credentials files replaced by /dev/null.
. "$ROOT/scripts/floci/env.sh"

echo "== Deploying the Lakehouse stack to Floci (scripts/floci/deploy.sh: cdk deploy Lakehouse -c emr=false)"
BUCKET=$("$ROOT/scripts/floci/deploy.sh" | tail -1)
echo "Lake bucket: $BUCKET"

echo "== Ingesting $DATE"
if [ -n "${AEMET_API_KEY:-}" ]; then
  aws ssm put-parameter --name /spain-energy-lakehouse/aemet-api-key --type SecureString \
    --value "$AEMET_API_KEY" --overwrite >/dev/null
  RESULT=$("$ROOT/scripts/floci/run-pipeline.sh" "{\"dates\": [\"$DATE\"]}")
  echo "$RESULT"
  grep -q '"SUCCEEDED"' <<<"$RESULT" || { echo "DailyPipeline did not succeed" >&2; exit 1; }
  AEMET_LINE="AEMET: ingested by the DailyPipeline state machine, today in Spain minus 5 (path unverified: no key in #40)"
else
  FUNCTION=$(aws cloudformation describe-stack-resources --stack-name Lakehouse --query \
    "StackResources[?ResourceType=='AWS::Lambda::Function' && starts_with(LogicalResourceId,'IngestionFunction')].PhysicalResourceId" \
    --output text)
  OUT="$REPORT_DIR/ingest-response.json"
  ERROR=$(aws lambda invoke --function-name "$FUNCTION" --cli-binary-format raw-in-base64-out \
    --payload "{\"date\": \"$DATE\"}" "$OUT" --query FunctionError --output text \
    --cli-read-timeout 180)  # above the Lambda timeout (120 s): the first call also pulls the Java 21 image
  [ "$ERROR" = None ] || { echo "Ingestion Lambda failed ($ERROR): $(<"$OUT")" >&2; exit 1; }
  AEMET_LINE="AEMET: skipped (no AEMET_API_KEY; REE ingested by invoking the ingestion Lambda directly)"
fi
echo "$AEMET_LINE"
BRONZE_KEY="bronze/ree/demand-real-time/date=$DATE/demand-real-time.json"
aws s3api head-object --bucket "$BUCKET" --key "$BRONZE_KEY" >/dev/null \
  || { echo "REE file for $DATE is not in bronze" >&2; exit 1; }

echo "== Spark jobs (local JVM, Glue catalog on Floci)"
"$ROOT/scripts/floci/run-spark-job.sh" "$BUCKET" bronze-to-silver "$DATE"
"$ROOT/scripts/floci/run-spark-job.sh" "$BUCKET" silver-to-gold "$DATE"

echo "== Row counts through Trino"
DATE_KEY="${DATE//-/}"
trino() { docker compose -f "$ROOT/docker-compose.yml" exec -T trino trino --catalog iceberg --output-format TSV "$@"; }
SILVER=$(trino --execute "SELECT count(*) FROM silver.ree_demand WHERE local_date = DATE '$DATE'")
GOLD=$(trino --execute "SELECT count(*) FROM gold.fact_demand_hourly WHERE date_key = $DATE_KEY")
HOURS=$(trino --execute "SELECT max(hours_in_day) FROM gold.dim_date WHERE date_key = $DATE_KEY")
# Expected only for the 25-hour DST day: 4 series x 300 five-minute values in silver, 4 series x 25 hours in gold.
EXP_SILVER="n/a" EXP_GOLD="n/a" EXP_HOURS="n/a"
if [ "$DATE" = 2026-10-25 ]; then EXP_SILVER=1200 EXP_GOLD=100 EXP_HOURS=25; fi
{
  echo "# Local demo report"
  echo
  echo "Date $DATE, Floci \`$FLOCI_IMAGE\`, Trino \`$(sed -n 's/^ *image: *\(trinodb\/trino:.*\)$/\1/p' "$ROOT/docker-compose.yml")\`, run at $(date -u +%Y-%m-%dT%H:%M:%SZ)."
  echo
  echo "- $AEMET_LINE"
  echo "- REE file in bronze: \`s3://$BUCKET/$BRONZE_KEY\`"
  if [ "$DATE" != 2026-10-25 ]; then
    echo "- Not the default day: the counts have no expected values, and the saved queries keep their fixed dates"
    echo "  (\`daily_profile\` and \`timestamp_offset_check\` read 2026-10-25), so they may describe another day."
  fi
  echo
  echo "| Check | Expected | Actual |"
  echo "|---|---|---|"
  echo "| \`silver.ree_demand\` rows of the day | $EXP_SILVER | $SILVER |"
  echo "| \`gold.fact_demand_hourly\` rows of the day | $EXP_GOLD | $GOLD |"
  echo "| \`gold.dim_date.hours_in_day\` | $EXP_HOURS | $HOURS |"
} >"$REPORT"
cat "$REPORT"

QUERIES_OK=true
"$ROOT/scripts/local/trino-queries.sh" "$DATE_KEY" || QUERIES_OK=false

COUNTS_OK=true
if [ "$DATE" = 2026-10-25 ] && { [ "$SILVER" != "$EXP_SILVER" ] || [ "$GOLD" != "$EXP_GOLD" ] || [ "$HOURS" != "$EXP_HOURS" ]; }; then
  echo "Wrong row counts: silver $SILVER (expected 1200), gold $GOLD (expected 100), hours_in_day $HOURS (expected 25)" >&2
  COUNTS_OK=false
fi
if [ "$COUNTS_OK" = false ] || [ "$QUERIES_OK" = false ]; then
  echo "Demo FAILED: see $REPORT" >&2
  exit 1
fi
echo "== Done. Report: $REPORT. Trino UI: http://localhost:8080. Remove everything with down.sh, next to this script"
