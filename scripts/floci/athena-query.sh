#!/usr/bin/env bash
# Spike #38, criterion 5: runs one SQL statement on Floci Athena (DuckDB sidecar) and prints the result rows.
# Usage: scripts/floci/athena-query.sh <bucket> "<sql>"   The `lakehouse` workgroup is a stub in Floci, so the
# query uses `primary` with an explicit output location.
set -euo pipefail
BUCKET="$1"; SQL="$2"
. "$(cd "$(dirname "$0")" && pwd)/env.sh"
ID=$(aws athena start-query-execution --work-group primary --query-string "$SQL" \
  --result-configuration "OutputLocation=s3://$BUCKET/athena-results/" --query QueryExecutionId --output text)
for _ in $(seq 1 120); do
  STATE=$(aws athena get-query-execution --query-execution-id "$ID" --query QueryExecution.Status.State --output text)
  case "$STATE" in SUCCEEDED|FAILED|CANCELLED) break ;; esac
  sleep 1
done
echo "$STATE"
if [ "$STATE" = SUCCEEDED ]; then
  aws athena get-query-results --query-execution-id "$ID" --query 'ResultSet.Rows[].Data[].VarCharValue' --output text
else
  aws athena get-query-execution --query-execution-id "$ID" --query QueryExecution.Status.StateChangeReason --output text
  exit 1
fi
