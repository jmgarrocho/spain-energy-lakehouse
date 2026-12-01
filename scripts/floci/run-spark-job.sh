#!/usr/bin/env bash
# Spike #38, criteria 4 and 5: a Spark job with the GLUE catalog against Floci, in local mode.
# Usage: scripts/floci/run-spark-job.sh <bucket> bronze-to-silver|silver-to-gold [date]
#        (after start.sh, cdk deploy and a pipeline run that wrote the day's REE file to bronze)
# - Bronze is copied from Floci S3 to a local directory: reading s3:// through Hadoop needs S3A locally (EMRFS
#   does it on EMR), which the spike leaves out. The Iceberg side (Glue catalog + S3FileIO) does go to Floci.
# - The Glue databases `silver` and `gold` are created here: Floci stubs AWS::Glue::Database in CloudFormation.
# - AWS_ENDPOINT_URL is unset for the job, so only the LAKE_* overrides (SparkSessions) point Iceberg at Floci.
set -euo pipefail
BUCKET="$1"; JOB="$2"; DATE="${3:-2026-10-25}"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
WORK="${TMPDIR:-/tmp}/floci-spike"; mkdir -p "$WORK"
. "$ROOT/scripts/floci/env.sh"

case "$JOB" in
  bronze-to-silver) MAIN=BronzeToSilverJob; ARGS=(--bronze-root "file://$WORK") ;;
  silver-to-gold) MAIN=SilverToGoldJob; ARGS=() ;;
  *) echo "job must be bronze-to-silver or silver-to-gold" >&2; exit 2 ;;
esac

aws s3 sync "s3://$BUCKET/bronze/" "$WORK/bronze/" --only-show-errors
for DB in silver gold; do
  aws glue get-database --name "$DB" >/dev/null 2>&1 \
    || aws glue create-database --database-input "{\"Name\":\"$DB\",\"LocationUri\":\"s3://$BUCKET/$DB\"}"
done

# Always rebuild: a stale jar without the LAKE_* overrides sends Iceberg's Glue calls to real AWS (report, section 4).
mvn -B -q -f "$ROOT/pom.xml" -pl spark-jobs -am package -DskipTests >/dev/null
JAR="$ROOT/spark-jobs/target/spark-jobs-0.1.0-SNAPSHOT-all.jar"
CP_FILE="$WORK/spark.classpath"
mvn -B -q -f "$ROOT/spark-jobs/pom.xml" dependency:build-classpath \
  -Dmdep.includeScope=provided -Dmdep.outputFile="$CP_FILE" >/dev/null
JVM_OPTS=$(mvn -B -q -f "$ROOT/spark-jobs/pom.xml" help:evaluate -Dexpression=spark.test.jvm.options -DforceStdout)

unset AWS_ENDPOINT_URL
export LAKE_GLUE_ENDPOINT=http://localhost:4566 LAKE_S3_ENDPOINT=http://localhost:4566 \
       LAKE_S3_PATH_STYLE_ACCESS=true LAKE_CLIENT_REGION="$AWS_REGION" \
       LAKE_ACCESS_KEY_ID=test LAKE_SECRET_ACCESS_KEY=test
# shellcheck disable=SC2086
java $JVM_OPTS -Dspark.master='local[*]' -Dspark.ui.enabled=false \
  -cp "$JAR:$(cat "$CP_FILE")" "dev.spainenergy.sparkjobs.$MAIN" \
  --date "$DATE" ${ARGS[@]+"${ARGS[@]}"} --catalog glue --warehouse "s3://$BUCKET"
