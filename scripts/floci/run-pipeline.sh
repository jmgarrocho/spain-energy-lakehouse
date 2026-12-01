#!/usr/bin/env bash
# Spike #38, criterion 3: starts the daily pipeline on Floci with the given input and waits for the result.
# Usage: scripts/floci/run-pipeline.sh '{"dates": ["2026-10-25"]}'
set -euo pipefail
. "$(cd "$(dirname "$0")" && pwd)/env.sh"
INPUT="${1:?usage: run-pipeline.sh '<execution input JSON>'}"
SM=$(aws stepfunctions list-state-machines --query "stateMachines[?contains(name,'DailyPipeline')].stateMachineArn | [0]" --output text)
QUEUE=$(aws sqs list-queues --query "QueueUrls[?contains(@,'FailureQueue')] | [0]" --output text)
aws sqs purge-queue --queue-url "$QUEUE"
EX=$(aws stepfunctions start-execution --state-machine-arn "$SM" --input "$INPUT" --query executionArn --output text)
for i in $(seq 1 60); do
  [ "$(aws stepfunctions describe-execution --execution-arn "$EX" --query status --output text)" != RUNNING ] && break
  [ "$i" = 60 ] && { echo "execution still RUNNING after 5 minutes: $EX" >&2; exit 1; }
  sleep 5
done
aws stepfunctions describe-execution --execution-arn "$EX" --query '[status,error,cause]' --output json
# The EventBridge rule delivers failures asynchronously: wait up to 30 s for the message.
for _ in $(seq 1 30); do
  COUNT=$(aws sqs get-queue-attributes --queue-url "$QUEUE" \
    --attribute-names ApproximateNumberOfMessages --query Attributes.ApproximateNumberOfMessages --output text)
  [ "$COUNT" -ge 1 ] && break
  sleep 1
done
echo "failure queue messages: $COUNT"
