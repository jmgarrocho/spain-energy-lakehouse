#!/usr/bin/env bash
# Spike #38, criterion 2: bootstraps and deploys the Lakehouse stack without EMR (-c emr=false, ADR-006) to Floci
# (never to AWS: env.sh replaces the AWS profile with dummy keys). Builds the jars first. LakehouseBudget is
# skipped: CDK's synth-time validation rejects AWS::Budgets::Budget in eu-north-1 (the #33 problem, ADR-005 there).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
. "$ROOT/scripts/floci/env.sh"
mvn -B -q -f "$ROOT/pom.xml" package -DskipTests
cd "$ROOT/infra"
cdk bootstrap aws://000000000000/"$AWS_REGION" -c alertEmail=alerts@example.com
cdk deploy Lakehouse --exclusively -c alertEmail=alerts@example.com -c emr=false --require-approval never
aws ssm put-parameter --name /spain-energy-lakehouse/aemet-api-key --type SecureString \
  --value dummy-not-a-key --overwrite >/dev/null
# The bucket of this stack (a RETAIN bucket from an earlier deploy may still exist in the same Floci).
BUCKET=$(aws cloudformation describe-stack-resources --stack-name Lakehouse --query \
  "StackResources[?ResourceType=='AWS::S3::Bucket' && starts_with(LogicalResourceId,'LakeBucket')].PhysicalResourceId" \
  --output text)
[ -n "$BUCKET" ] && [ "$BUCKET" != None ] || { echo "Lake bucket not found in stack Lakehouse" >&2; exit 1; }
echo "$BUCKET"
