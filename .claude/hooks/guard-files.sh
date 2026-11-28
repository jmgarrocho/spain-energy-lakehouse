#!/usr/bin/env bash
# PreToolUse(Read|Edit|Write): block access to secret files.
path=$(jq -r '.tool_input.file_path // ""') || { echo "Blocked by guard-files: unreadable hook input (fail closed)." >&2; exit 2; }
case "$path" in
  *.env|*.env.*|*/.env|*.pem|*credentials*|*/.aws/*)
    echo "Blocked by guard-files: '$path' may contain secrets. Use SSM Parameter Store instead." >&2
    exit 2 ;;
esac
exit 0
