# ingestion (Lambda, Java 21)

Hexagonal layout, enforced by ArchUnit:
```
dev.spainenergy.ingestion
  application/   use cases (e.g. IngestHourlyDemand); depend on ports only
  ports/         interfaces (ReeDataSource, RawStore) and the types they use (ReeDataset)
  adapters/in/   Lambda handler: parses the event, calls the use case
  adapters/out/  REE/AEMET HTTP clients (java.net.http), S3 writer (AWS SDK v2)
```
- Only `adapters/` may import `software.amazon.*`.
- Bronze is raw: store the API response bytes unchanged. Key: `bronze/<source>/<dataset>/date=YYYY-MM-DD/<name>.json`.
  Same input date → same key, so re-runs overwrite instead of duplicating.
- Fail the whole invocation on API errors; never write partial files.
- Tests use hand-written fakes for ports; no network in unit tests.
- Datasets are fetched and written one at a time. With one dataset nothing is written on failure; when a second
  dataset is added, a failure can leave the day incomplete (each object is still complete). Accepted: a re-run
  overwrites the day, and silver must refuse incomplete days (#6). Decided in #3.
- Environment: `BUCKET_NAME` (required, the constructor fails without it) and `REE_BASE_URL` (optional, unset in
  AWS; the end-to-end test points it to a local stub). S3 endpoint overrides use the SDK's own `AWS_ENDPOINT_URL_S3`.
- End-to-end tests (`*IT`, Failsafe, after `package`): the shaded jar runs in a child JVM through the no-arg
  constructor against LocalStack S3 (Testcontainers, image pinned in the parent pom). They need Docker and are
  skipped without it; CI (GitHub Actions `ubuntu-latest`) has Docker, so they run there. Added in #15.
