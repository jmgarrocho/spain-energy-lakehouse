#!/usr/bin/env bash
# UserPromptSubmit / Stop: append a timestamp per branch to .ai/sessions.log.
# The real time of a story is computed from these events by story-time.sh.
dir="${CLAUDE_PROJECT_DIR:-$(pwd)}"
branch=$(git -C "$dir" branch --show-current 2>/dev/null || echo unknown)
mkdir -p "$dir/.ai"
printf '%s\t%s\t%s\t%s\n' "$(date +%s)" "$(date '+%Y-%m-%dT%H:%M:%S')" "$branch" "${1:-event}" >> "$dir/.ai/sessions.log"
cat >/dev/null   # consume hook input
exit 0
