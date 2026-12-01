#!/usr/bin/env bash
# Local demo (#40): the whole lakehouse on one machine, no AWS account. Floci emulates AWS and Trino (the engine
# behind Athena) runs the saved Athena queries. Usage: scripts/local/demo.sh [date]   (default 2026-10-25, the
# 25-hour DST day). Run it again on the same containers to check idempotency; remove everything with down.sh.
# Without AEMET_API_KEY, REE is ingested by invoking the ingestion Lambda directly and AEMET is skipped; with it, the
# key goes to Floci's SSM and the whole DailyPipeline state machine runs (REE, then AEMET).
# After gold, the deployed insights Lambda is pointed at Ollama and Trino (#42) and writes the daily summary; the
# report shows it and checks its facts against gold. Needs jq. OLLAMA_MODEL picks another Ollama model.
set -Eeuo pipefail
DATE="${1:-2026-10-25}"
# The date goes into SQL and JSON: check its format before anything starts (decided in #40).
[[ $DATE =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] || { echo "usage: demo.sh [YYYY-MM-DD] (got '$DATE')" >&2; exit 2; }
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
. "$ROOT/scripts/local/lib.sh"
command -v jq >/dev/null || { echo "jq is required (reads the daily summary JSON)" >&2; exit 1; }
# Small enough for CPU-only Docker on macOS (~1 GB download, unverified timing). Kept in the ollama-models volume.
OLLAMA_MODEL="${OLLAMA_MODEL:-qwen2.5:1.5b}"
# It goes to `ollama pull` and into JSON: same format check as the date (decided in #42 review).
[[ $OLLAMA_MODEL =~ ^[A-Za-z0-9._:/-]+$ && $OLLAMA_MODEL != -* ]] \
  || { echo "OLLAMA_MODEL must be an Ollama model tag such as qwen2.5:1.5b (got '$OLLAMA_MODEL')" >&2; exit 2; }
REPORT="$ROOT/target/local-demo/report.md"
REPORT_DIR="$(dirname "$REPORT")"
# Clear the previous run first, so a run that fails half-way never leaves an older report saying OK.
rm -rf "$REPORT_DIR"
mkdir -p "$REPORT_DIR"
echo "# Local demo report: run started $(date -u +%Y-%m-%dT%H:%M:%SZ), incomplete" >"$REPORT"
# Any command that stops the run also marks the report, so a report without a FAILED line is a complete run (#42).
trap 'echo; echo "FAILED: demo.sh stopped at line $LINENO (exit $?); this report is incomplete." >>"$REPORT"' ERR

# The #38 spike's Floci (scripts/floci/start.sh) holds port 4566; it is not this demo's, so name it, never remove it.
if [ -n "$(docker ps -q --filter name=^floci$)" ]; then
  echo "A 'floci' container from scripts/floci/start.sh (#38) holds port 4566. Remove it first: docker rm -f floci" >&2
  exit 1
fi
echo "== Starting Floci ($FLOCI_IMAGE), Trino and Ollama"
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

echo "== Daily summary: insights Lambda with Ollama ($OLLAMA_MODEL) and gold through Trino"
SUMMARY_OK=true
dc() { docker compose -f "$ROOT/docker-compose.yml" "$@"; }
# A no-op once the model is in the volume. Its progress bars are only shown if the pull fails.
dc exec -T ollama ollama pull "$OLLAMA_MODEL" >"$REPORT_DIR/ollama-pull.log" 2>&1 \
  || { tail -5 "$REPORT_DIR/ollama-pull.log" >&2; echo "ollama pull $OLLAMA_MODEL failed" >&2; exit 1; }
INSIGHTS=$(aws cloudformation describe-stack-resources --stack-name Lakehouse --query \
  "StackResources[?ResourceType=='AWS::Lambda::Function' && starts_with(LogicalResourceId,'InsightsFunction')].PhysicalResourceId" \
  --output text)
# The local variables replace the deployed ones (Athena and Bedrock): InsightsHandler then wires Ollama and Trino.
# The Lambda container joins the compose network (#40), so it reaches both by service name.
aws lambda update-function-configuration --function-name "$INSIGHTS" --environment "$(jq -cn \
  --arg b "$BUCKET" --arg m "$OLLAMA_MODEL" \
  '{Variables: {BUCKET_NAME: $b, OLLAMA_BASE_URL: "http://ollama:11434", OLLAMA_MODEL_NAME: $m,
    TRINO_JDBC_URL: "jdbc:trino://trino:8080/iceberg"}}')" >/dev/null
aws lambda wait function-updated --function-name "$INSIGHTS"
OUT="$REPORT_DIR/insights-response.json"
STARTED=$SECONDS
ERROR=$(aws lambda invoke --function-name "$INSIGHTS" --cli-binary-format raw-in-base64-out \
  --payload "{\"date\": \"$DATE\"}" "$OUT" --query FunctionError --output text \
  --cli-read-timeout 240)  # above the Lambda timeout (180 s)
ELAPSED=$((SECONDS - STARTED))
SUMMARY_KEY="insights/daily_summary/local_date=$DATE/summary.json"
SUMMARY_FILE="$REPORT_DIR/summary.json"
{ echo; echo "## Daily summary (insights Lambda, Ollama + Trino)"; echo; } >>"$REPORT"
if [ "$ERROR" != None ]; then
  echo "Insights Lambda failed ($ERROR): $(<"$OUT")" >&2
  echo "FAILED: the insights Lambda returned $ERROR (see insights-response.json)." >>"$REPORT"
  SUMMARY_OK=false
else
  aws s3 cp "s3://$BUCKET/$SUMMARY_KEY" "$SUMMARY_FILE" >/dev/null
  # The facts are computed in Java (ADR-003); two of them are recomputed here in SQL from gold. Same engine and tables
  # as the Lambda's read, so this checks the Java arithmetic and the JSON, not the read path (decided in #42 review).
  AVG_TRINO=$(trino --execute "SELECT avg(f.avg_demand_mw) FROM gold.fact_demand_hourly f
    JOIN gold.dim_series s ON s.series_key = f.series_key WHERE f.date_key = $DATE_KEY AND s.series_code = 'real'")
  AVG_SUMMARY=$(jq -r '.facts.avg_real_demand_mw' "$SUMMARY_FILE")
  HOURS_SUMMARY=$(jq -r '.facts.hours_in_day' "$SUMMARY_FILE")
  # Complete real hours in the gold fact, not dim_date.hours_in_day: both that and the summary come from
  # SpanishDay.hours(), so only the fact grain can disagree (decided in #42 review). Works for any date.
  HOURS_FACT=$(trino --execute "SELECT count(*) FROM gold.fact_demand_hourly f
    JOIN gold.dim_series s ON s.series_key = f.series_key
    WHERE f.date_key = $DATE_KEY AND s.series_code = 'real' AND f.interval_count = 12")
  AVG_CHECK=$(awk -v a="$AVG_SUMMARY" -v b="$AVG_TRINO" 'BEGIN { d = a - b; if (d < 0) d = -d; print (d < 0.001 ? "OK" : "FAILED") }')
  HOURS_CHECK=$([ "$HOURS_SUMMARY" = "$HOURS_FACT" ] && echo OK || echo FAILED)
  [ "$AVG_CHECK" = OK ] && [ "$HOURS_CHECK" = OK ] || SUMMARY_OK=false
  {
    echo "\`s3://$BUCKET/$SUMMARY_KEY\`, model \`$(jq -r .model_id "$SUMMARY_FILE")\`," \
      "prompt \`$(jq -r .prompt_version "$SUMMARY_FILE")\`, Lambda invocation ${ELAPSED} s."
    echo
    echo "> $(jq -r .summary "$SUMMARY_FILE" | tr '\n' ' ')"
    echo
    echo "Unverified numbers (in the text, not in the facts; a warning, not a failure): $(jq -c .unverified_numbers "$SUMMARY_FILE")"
    echo
    echo "| Fact check | Summary | Recomputed in SQL from gold | Result |"
    echo "|---|---|---|---|"
    echo "| \`facts.hours_in_day\` vs complete \`real\` hours in the fact | $HOURS_SUMMARY | $HOURS_FACT | $HOURS_CHECK |"
    echo "| \`facts.avg_real_demand_mw\` | $AVG_SUMMARY | $AVG_TRINO | $AVG_CHECK |"
  } >>"$REPORT"
fi
sed -n '/^## Daily summary/,$p' "$REPORT"

COUNTS_OK=true
if [ "$DATE" = 2026-10-25 ] && { [ "$SILVER" != "$EXP_SILVER" ] || [ "$GOLD" != "$EXP_GOLD" ] || [ "$HOURS" != "$EXP_HOURS" ]; }; then
  echo "Wrong row counts: silver $SILVER (expected 1200), gold $GOLD (expected 100), hours_in_day $HOURS (expected 25)" >&2
  COUNTS_OK=false
fi
if [ "$COUNTS_OK" = false ] || [ "$QUERIES_OK" = false ] || [ "$SUMMARY_OK" = false ]; then
  echo "Demo FAILED: see $REPORT" >&2
  exit 1
fi
echo "== Done. Report: $REPORT. Trino UI: http://localhost:8080. Remove everything with down.sh, next to this script"
