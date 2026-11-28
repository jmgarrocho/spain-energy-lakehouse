#!/usr/bin/env bash
# Stop: before Claude finishes a turn, format and compile the modules it touched.
# Exit 2 sends the error back to Claude, which must fix it before stopping.
input=$(cat)
[[ "$(jq -r '.stop_hook_active // false' <<<"$input")" == "true" ]] && exit 0   # avoid loops
dir="${CLAUDE_PROJECT_DIR:-$(pwd)}"; cd "$dir" || exit 0
modules=$(git status --porcelain | awk '{print $2}' | grep '\.java$' | cut -d/ -f1 | sort -u | while read -r m; do [[ -f "$m/pom.xml" ]] && echo "$m"; done | paste -sd, -)
[[ -z "$modules" ]] && exit 0
mvn -B -q spotless:apply -pl "$modules" >/dev/null 2>&1
if ! out=$(mvn -B -q test-compile -pl "$modules" -am 2>&1); then
  echo "Compilation failed in [$modules]. Fix it before finishing:" >&2
  grep -E '\[ERROR\]' <<<"$out" | head -20 >&2
  exit 2
fi
exit 0
