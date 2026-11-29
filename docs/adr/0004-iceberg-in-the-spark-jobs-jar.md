# ADR-004: Iceberg shipped in the Spark jobs jar, not EMR Serverless's own Iceberg

- Status: Accepted
- Date: 2026-11-29

## Context
The jobs run on EMR Serverless `emr-7.14.0` (Spark 3.5.8). EMR ships its own Iceberg and the docs add it to a job
with `spark.jars=/usr/share/aws/iceberg/lib/iceberg-spark3-runtime.jar`
([Using Iceberg](https://docs.aws.amazon.com/emr/latest/EMR-Serverless-UserGuide/using-iceberg.html)). The release
page does not say which Iceberg version that is. The tests run Iceberg 1.12.0, and the jobs rely on its behavior
(`WHEN NOT MATCHED BY SOURCE`, the `GlueCatalog` table locations checked in the 1.12.0 source in #5).

## Options
1. Shade `iceberg-spark-runtime` 1.12.0 and `iceberg-aws-bundle` 1.12.0 into a `spark-jobs` `-all` jar (117 MB).
2. Use EMR's Iceberg (`spark.jars`, scope `provided`): a 40 kB jar, but production runs a version the tests never ran.
3. Shade only `iceberg-spark-runtime` (48 MB) and use the AWS SDK v2 that EMR provides (unverified that it is on the
   classpath by default).

## Decision
Option 1. Production runs exactly the Iceberg the tests run, and the job does not depend on what an EMR release bundles.

## Consequences
- `iceberg-aws-bundle` contains the AWS SDK v2 without relocated packages. If EMR also puts an SDK on the classpath,
  the two can clash (unverified). The first demo run checks it. If they clash, switch to option 3.
- Every new jar is a 117 MB CDK asset upload on deploy. Storage is a fraction of a cent per month.
- Upgrading Iceberg is a pom change plus a deploy; nothing depends on the EMR release.
- Revisit when an EMR release documents an Iceberg version that is equal to or newer than the one in the pom.
