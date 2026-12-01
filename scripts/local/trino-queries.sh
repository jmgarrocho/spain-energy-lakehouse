#!/usr/bin/env bash
# Runs every saved Athena query (infra/src/main/resources/athena/*.sql), unchanged, on the local Trino over Floci's
# Glue and S3, and appends the results to target/local-demo/report.md (#40). Order: timestamp_offset_check first
# (it shows the real type of hour_start_utc, infra/CLAUDE.md), then the view DDL, then the rest by name.
# For the 25-hour DST day (date_key 20261025), daily_profile and timestamp_offset_check must return 25 rows with
# local hour 2 twice, offset 120 (CEST) then 60 (CET); otherwise the script exits 1. A query that fails is reported
# as FAILED with Trino's error and also makes the script exit 1: all 7 run today, so a failure is a regression
# (decided in #40).
# Usage: scripts/local/trino-queries.sh [date_key]   (after demo.sh has loaded gold)
set -euo pipefail
DATE_KEY="${1:-20261025}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
. "$ROOT/scripts/local/lib.sh"
SQL_DIR="$ROOT/infra/src/main/resources/athena"
REPORT="$ROOT/target/local-demo/report.md"
REPORT_DIR="$(dirname "$REPORT")"
DETAILS="$REPORT_DIR/details.md"
mkdir -p "$REPORT_DIR"
: >"$DETAILS"
trino() { docker compose -f "$ROOT/docker-compose.yml" exec -T trino trino --catalog iceberg "$@"; }

FILES=("$SQL_DIR/timestamp_offset_check.sql" "$SQL_DIR/create_view_demand_hourly_wide.sql")
for f in "$SQL_DIR"/*.sql; do
  case "$(basename "$f")" in
    timestamp_offset_check.sql | create_view_demand_hourly_wide.sql) ;;
    *) FILES+=("$f") ;;
  esac
done

{
  echo
  echo "## Saved Athena queries on Trino"
  echo
  echo "| Query | Result | Rows |"
  echo "|---|---|---|"
} >>"$REPORT"
DST_ERRORS=0
FAILED_QUERIES=0
for f in "${FILES[@]}"; do
  NAME=$(basename "$f" .sql)
  OUT="$REPORT_DIR/$NAME.tsv"
  ERR_FILE="$REPORT_DIR/$NAME.err"
  if trino --output-format TSV_HEADER --execute "$(<"$f")" >"$OUT" 2>"$ERR_FILE"; then
    ROWS=$(($(wc -l <"$OUT") - 1))
    [ "$ROWS" -ge 0 ] || ROWS=0
    echo "| \`$NAME\` | OK | $ROWS |" >>"$REPORT"
    { echo; echo "### $NAME"; echo; echo '```'; head -40 "$OUT"; echo '```'; } >>"$DETAILS"
  else
    ERR=$(grep -m1 -E 'failed|ERROR|Exception' "$ERR_FILE" || head -1 "$ERR_FILE")
    echo "| \`$NAME\` | FAILED: ${ERR//|/\\|} | |" >>"$REPORT"
    { echo; echo "### $NAME (FAILED)"; echo; echo '```'; head -40 "$ERR_FILE"; echo '```'; } >>"$DETAILS"
    : >"$OUT"
    FAILED_QUERIES=$((FAILED_QUERIES + 1))
  fi
  # DST check: 25 rows, local hour 2 twice with offsets 120 then 60 (columns read by name from the header).
  if [ "$DATE_KEY" = 20261025 ] && { [ "$NAME" = daily_profile ] || [ "$NAME" = timestamp_offset_check ]; }; then
    CHECK=$(awk -F'\t' 'NR == 1 { for (i = 1; i <= NF; i++) col[$i] = i; next }
      { rows++; if ($col["local_hour"] == 2) h2 = h2 (h2 == "" ? "" : " ") $col["utc_offset_minutes"] }
      END { print rows + 0 " rows, hour 2 offsets [" h2 "]" }' "$OUT")
    if [ "$CHECK" = "25 rows, hour 2 offsets [120 60]" ]; then
      echo "| \`$NAME\` DST check | OK: $CHECK | |" >>"$REPORT"
    else
      echo "| \`$NAME\` DST check | FAILED: expected 25 rows, hour 2 offsets [120 60]; got $CHECK | |" >>"$REPORT"
      DST_ERRORS=$((DST_ERRORS + 1))
    fi
  fi
done
{ echo; echo "Query results and errors: [details.md](details.md)."; } >>"$REPORT"
sed -n '/^## Saved Athena queries on Trino/,$p' "$REPORT"
if [ "$DST_ERRORS" -ne 0 ] || [ "$FAILED_QUERIES" -ne 0 ]; then
  echo "$FAILED_QUERIES query(ies) and $DST_ERRORS DST check(s) failed" >&2
  exit 1
fi
