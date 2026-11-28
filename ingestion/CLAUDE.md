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
