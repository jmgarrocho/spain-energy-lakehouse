# spark-jobs (Spark 3.5, Java 17)

- Java 17 target: Spark 3.5 does not support 21 (ADR-001). Builds use JDK 21 with `--release 17`.
  Tests run Spark on the build JDK (21) with the `--add-opens` flags in `spark.test.jvm.options`
  (spark-jobs pom); this works for local tests but is not an officially supported Spark runtime.
- One Iceberg catalog named `lake` (`SparkSessions`): Hadoop catalog on disk locally, Glue on AWS.
  Optional `LAKE_*` environment variables (`SparkSessions.GLUE_OVERRIDES`) point the GLUE catalog at a local
  emulator (Floci, spike #38); they are unset in AWS, where nothing changes. `LAKE_GLUE_ENDPOINT` and
  `LAKE_S3_ENDPOINT` go together or the session fails, so data and tables never split between the emulator and
  the real account (decided in #38).
- Dataset API with explicit schemas (`StructType`) or Java beans/encoders; never infer schemas from bronze.
- Tables are Apache Iceberg in the Glue Data Catalog. Writes are idempotent: `MERGE INTO` on the grain keys.
- Timestamps in UTC (`TimestampType`); derive Spain local date/hour only as extra columns.
- Data quality checks with Deequ run after each write; a failed check fails the job.
- Tests: local `SparkSession` (`local[2]`), a few inline rows, no S3.
- Grain and table definitions live in `docs/model/`; update them when a schema changes.
