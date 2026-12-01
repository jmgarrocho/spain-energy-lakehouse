# insights (Lambda, Java 21)

Daily LLM summary of one Spanish day of gold demand (#12). Forecast with Tribuo comes in #11.

Hexagonal layout, enforced by ArchUnit (`ArchitectureTest`):
```
dev.spainenergy.insights
  application/   SummarizeDay (use case), DailyFacts (pure computation), SummaryPrompt, DailySummary, SummaryKey
  ports/         GoldDemandReader, SummaryWriter (the LLM), SummaryStore and the types they use (HourlyDemand,
                 DemandSeries = a day's real + forecasted rows, GeneratedSummary)
  adapters/in/   InsightsHandler: Lambda entry point
  adapters/out/  GoldQuery + GoldRows (the gold SQL and its cell parsing, shared by both readers),
                 athena/AthenaGoldReader, trino/TrinoGoldReader (local demo), llm/LangChain4jSummaryWriter,
                 s3/S3SummaryStore
```
- Only `adapters/` may import `software.amazon.*`, `com.amazonaws.*`, `dev.langchain4j.*`, `java.sql.*` or `io.trino.*`.
- The numbers are computed in Java (`DailyFacts`); the LLM only turns them into prose. The prompt holds the
  facts and nothing else (no raw rows), and nothing is ever parsed back from the LLM text. Decided in ADR-003.
- `SummaryPrompt.VERSION` changes whenever the prompt text changes; it is stored with every summary. The fixed
  instructions (`SummaryPrompt.SYSTEM`) go as the system message and the facts as the only user message (decided in
  #12); temperature 0 and max output tokens (400) are set on the model in the wiring, Bedrock or Ollama (`numPredict`).
- `NumberCheck` compares the numbers in the LLM text with those in the facts prompt (by absolute value, thousands
  commas removed). Unmatched ones go to `unverified_numbers` in the JSON and a WARN log line; the run never fails
  for them (decided in #12). Limits: numbers in words are not seen; a correct value in another unit (`21.15 GW`)
  is reported.
- Facts: the average of hourly `real` (`avg_demand_mw`); the peak and minimum are the day's highest and lowest
  5-minute `real` values (`max_demand_mw`, `min_demand_mw`) with the hour they fell in (earliest hour wins a tie;
  decided in #12); the forecast error on the hourly averages: MAE in MW, WAPE in % (`Σ|real − forecasted| / Σ real`, not
  MAPE) and the signed bias `mean(real − forecasted)` (positive = forecast too low, the ADR-002 definition). A zero
  average real demand fails. Decided in #12.
- A day is complete when both `real` and `forecasted` have one row per hour of the Spanish day (23, 24 or 25,
  from `SpanishDay.hours()`), each hour inside the day's UTC bounds, not repeated and built from all 12 five-minute
  values (`interval_count`; decided in #12, since Deequ (#8) only comes in v1.1). Anything else fails
  before the LLM is called. Local times are shown in Europe/Madrid with the zone abbreviation (`02:00 CEST`,
  `02:00 CET`) so the repeated October hour is unambiguous.
- Output: `insights/daily_summary/local_date=YYYY-MM-DD/summary.json` in the lake bucket. Same date, same key, so a re-run
  overwrites. Nothing is written when any step fails. The partition is `local_date` (as in silver), not the reserved
  word `date`; the body repeats it as `local_date` so a file is self-describing (decided in #12). A future Athena
  table over it must not declare `local_date` as a data column too (unverified).
- No lineage to gold: the summary stores no gold snapshot id. Re-running gold for a day must re-run insights for that
  day (the pipeline runs gold, then insights). Decided in #12; see `docs/model/gold.md`, Load rules.
- Event `{"date": "YYYY-MM-DD"}` (optional; default yesterday in Spain). Same contract as `ingestion`: a malformed
  date, today or a future day fails before any query.
- Jar: shaded, ~27 MB (~16.5 MB before #42; `trino-jdbc` adds ~10.4 MB, `langchain4j-ollama` uses the JDK HTTP client). Netty and the Apache HTTP clients are excluded; every AWS client (Athena, S3, Bedrock)
  uses the URLConnection client. LangChain4j's async Bedrock client (Netty) is created lazily and never used.
- Athena polling is bounded (`ATHENA_MAX_POLLS` = 60 checks, 1 s apart, ~60 s). Past it the reader calls
  `StopQueryExecution` and fails with the query id (decided in #12), so the Lambda role needs
  `athena:StopQueryExecution` too.
- Bedrock: only the AWS SDK retries, inside a 60 s `apiCallTimeout`; LangChain4j retries are off (`maxRetries(0)`;
  its default is 2). Worst case of one invocation: ~60 s Athena + ~60 s Bedrock ≈ 2 min, so the Lambda timeout
  (CDK follow-up) should be about 3 min. Decided in #12.
- A NULL, missing or unreadable cell from the gold reader (Athena or Trino, both through `GoldRows`) fails with the row number, series, hour and column name
  (decided in #12); nothing is filtered out in SQL.
- Tests use hand-written fakes (ports, `AthenaClient`, `S3Client`, LangChain4j `ChatModel`, JDBC `Connection`/`Statement`/`ResultSet` in `FakeJdbc`); no network.

Environment (production wiring in `InsightsHandler`):
| Variable | Purpose |
|---|---|
| `BUCKET_NAME` | Lake bucket for the summary |
| `ATHENA_WORKGROUP` | Athena workgroup (default `primary`) |
| `ATHENA_OUTPUT_LOCATION` | `s3://…/` for query results; optional if the workgroup sets one (CDK leaves it unset: the `lakehouse` workgroup enforces its own) |
| `BEDROCK_MODEL_ID` | Bedrock model or inference profile id (e.g. a Claude Haiku EU profile, unverified); not needed with Ollama |
| `OLLAMA_BASE_URL`, `OLLAMA_MODEL_NAME` | Local demo only (#42): both set → Ollama instead of Bedrock, `model_id` = the Ollama model name; one without the other fails at startup |
| `TRINO_JDBC_URL` | Local demo only (#42): set → gold read through Trino over JDBC (`TrinoGoldReader`) instead of Athena |

The choice is made once in `InsightsHandler.wiring(env)`; a blank value counts as unset. CDK sets none of the local
variables, so the deployed Lambda is Bedrock + Athena; `scripts/local/demo.sh` sets them on the Lambda deployed to
Floci. Ollama runs with temperature 0, `numPredict` 400 (the same cap) and a 150 s timeout, below the 3 min Lambda
timeout; no LangChain4j retries. Trino runs the same `GoldQuery` text as Athena (`to_iso8601` exists in both), with
a 20 s JDBC query timeout, so the local worst case (~20 s + 150 s) stays below the Lambda timeout.

Before the first real run (with #13): check that Athena returns `to_iso8601(hour_start_utc)` with an offset
(`…Z` or `+00:00`), i.e. that it reads the column as `timestamp with time zone`. `AthenaGoldReader` parses it with
`ISO_DATE_TIME` and fails every row otherwise (loudly; nothing is written). Kept as is, decided in #12.

Deployed by `infra` (#26): `InsightsFunction` (512 MB, 3 min timeout), run by `DailyPipeline` after `SilverToGold`
on transform runs only. See `infra/CLAUDE.md`.
