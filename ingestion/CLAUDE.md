# ingestion (Lambda, Java 21)

Hexagonal layout, enforced by ArchUnit:
```
dev.spainenergy.ingestion
  application/   use cases (e.g. IngestHourlyDemand); depend on ports only
  ports/         interfaces (ReeDataSource, AemetDataSource, RawStore) and their types (ReeDataset, AemetDataset)
  adapters/in/   Lambda handler: parses the event, calls the use case
  adapters/out/  REE/AEMET HTTP clients (java.net.http, shared deadline in http/BoundedExchange), S3 writer,
                 SSM API key reader (AWS SDK v2)
```
- Only `adapters/` may import `software.amazon.*`.
- Bronze is raw: store the API response bytes unchanged. Key: `bronze/<source>/<dataset>/date=YYYY-MM-DD/<name>.json`.
  Same input date → same key, so re-runs overwrite instead of duplicating.
- Fail the whole invocation on API errors; never write partial files.
- Tests use hand-written fakes for ports; no network in unit tests.
- Datasets are fetched and written one at a time. With one dataset nothing is written on failure; when a second
  dataset is added, a failure can leave the day incomplete (each object is still complete). Accepted: a re-run
  overwrites the day, and silver must refuse incomplete days (#6). Decided in #3.
- Event `{"source": "ree" | "aemet", "date": "YYYY-MM-DD"}`, both optional; no `source` means REE, so the daily
  schedule's `{}` is unchanged. An unknown source fails before any call (#4). So never make this Lambda the
  direct target of an EventBridge rule without an input transformer: the envelope's `source` (`aws.events`, ...)
  would fail as unknown (decided in #4). In AWS, the daily pipeline's `IngestWeather` step sends
  `{"source": "aemet"}` once per execution (#35, `infra/CLAUDE.md`).
- AEMET (#4): daily climatological values of all stations, one request per day (`T00:00:00UTC`–`T23:59:59UTC`),
  two steps (the API returns a temporary `datos` URL, fetched at once without the key). The day defaults to today
  in Spain minus 5 (AEMET publishes about 4 days late, FAQ v1.4 question 4.2); a more recent date fails before any
  call. Any `estado` other than 200, or a data file that is not a JSON array, fails the invocation; an empty array
  `[]` is stored as is (decided in #4: the silver weather job must refuse a day with no stations). Rate limit:
  40 requests per minute per key. Bronze keeps AEMET's bytes unchanged (encoding unverified, a silver concern).
- Environment: `BUCKET_NAME` (required, the constructor fails without it) and `REE_BASE_URL` (optional, unset in
  AWS; the end-to-end test points it to a local stub). AEMET, read on its first event only: `AEMET_API_KEY_PARAMETER`
  (required for AEMET, name of the SSM SecureString with the key, read with decryption and cached per container: after
  rotating the key, update the Lambda configuration or wait for a cold start; SSM errors are not wrapped, so Step
  Functions does not retry them, decided in #4)
  and `AEMET_BASE_URL` (optional, same rules as `REE_BASE_URL`). S3 endpoint overrides use the SDK's own `AWS_ENDPOINT_URL_S3`.
- End-to-end tests (`*IT`, Failsafe, after `package`): the shaded jar runs in a child JVM through the no-arg
  constructor against LocalStack S3 (Testcontainers, image pinned in the parent pom). They need Docker and are
  skipped without it; CI (GitHub Actions `ubuntu-latest`) has Docker, so they run there. Added in #15.
  `-Pfloci` (profile in the ingestion pom, image `floci.image` in the parent pom) runs them on Floci instead (the image is declared a compatible substitute;
  all 12 pass, spike #38, `docs/local-emulation.md`). The default stays `localstack/localstack:4.12`.
