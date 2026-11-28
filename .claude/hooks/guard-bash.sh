#!/usr/bin/env bash
# PreToolUse(Bash): deterministic guardrails. Exit 2 blocks the command and tells Claude why.
cmd=$(jq -r '.tool_input.command // ""') || { echo "Blocked by guard-bash: unreadable hook input (fail closed)." >&2; exit 2; }
block() { echo "Blocked by guard-bash: $1" >&2; exit 2; }

# 1. Never push to main (it is protected on GitHub too: defense in depth).
if [[ "$cmd" =~ git[[:space:]]+push ]]; then
  [[ "$cmd" =~ (^|[[:space:]:])(main|master)([[:space:]]|$) ]] && block "push to main is not allowed; open a PR from a feature branch."
  branch=$(git -C "${CLAUDE_PROJECT_DIR:-.}" branch --show-current 2>/dev/null)
  [[ "$branch" == "main" && ! "$cmd" =~ origin[[:space:]]+[^[:space:]]+ ]] && block "current branch is main; create a feature branch first."
  [[ "$cmd" =~ (--force([[:space:]]|$)|[[:space:]]-f([[:space:]]|$)) ]] && block "force push is not allowed (use --force-with-lease on your own branch if really needed)."
fi

# 2. No AI attribution trailers in commits (project rule).
if [[ "$cmd" =~ git[[:space:]]+commit ]] && grep -qi 'co-authored-by' <<<"$cmd"; then
  block "commits must not include Co-Authored-By trailers; AI usage is documented in AI-LOG.md."
fi

# 3. Never print secrets.
if [[ "$cmd" =~ (cat|less|more|head|tail|grep|source)[[:space:]].*(\.env|\.pem|credentials) ]]; then
  block "reading secret files is not allowed."
fi
exit 0
