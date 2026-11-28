#!/usr/bin/env bash
# Usage: story-time.sh <branch> [idle_minutes=30]
# Active time on a branch = sum of gaps between consecutive events, ignoring gaps longer than the idle threshold.
branch="${1:?branch required}"; idle=$(( ${2:-30} * 60 ))
log="${CLAUDE_PROJECT_DIR:-$(git rev-parse --show-toplevel)}/.ai/sessions.log"
[[ -f "$log" ]] || { echo "0h 0m (no events)"; exit 0; }
awk -F'\t' -v b="$branch" -v idle="$idle" '
  $3 == b { if (prev && $1 - prev <= idle) total += $1 - prev; prev = $1; n++ }
  END { printf "%dh %dm (%d events)\n", total/3600, (total%3600)/60, n }' "$log"
