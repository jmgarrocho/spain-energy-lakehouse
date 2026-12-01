# Insights outputs

Files written to the lake bucket by the `insights` Lambda. They are not Iceberg tables: they are small JSON
documents, one per day. An Athena table over them is not planned yet.

## `insights/daily_summary`

The daily LLM summary of electricity demand (#12), written by `SummarizeDay`. Design:
[ADR-003](../adr/0003-llm-summary-bedrock-langchain4j-facts-in-code.md).

**Grain:** one Spanish calendar day (Europe/Madrid).
**Key and path:** `insights/daily_summary/local_date=YYYY-MM-DD/summary.json`. The key depends only on the date, so
a re-run for a day overwrites the same object: no duplicates, and the same `facts`. `summary` and
`unverified_numbers` come from the LLM and may differ between runs.
**Partitioning:** Hive-style `local_date=` prefix, like `silver.ree_demand.local_date` (not the reserved word `date`).
**Source:** `gold.fact_demand_hourly` joined to `gold.dim_series`, series `real` and `forecasted`, one `date_key`
partition (see [gold.md, Consumers](gold.md#consumers)).

A summary is written only for a complete day: both series with one row per hour of the day (23, 24 or 25), each
built from all 12 five-minute values. Otherwise nothing is written and the run fails.

| Field | JSON type | Unit | Description |
|---|---|---|---|
| `local_date` | string | | `YYYY-MM-DD`, the Spanish day; repeats the path partition so a file is self-describing |
| `facts.hours_in_day` | number | hours | 23, 24 or 25 |
| `facts.avg_real_demand_mw` | number | MW | Mean of the hourly `real` `avg_demand_mw` |
| `facts.max_real_demand.hour_start_utc` | string | | ISO-8601 UTC start of the hour holding the day's highest 5-minute `real` value (earliest hour on a tie) |
| `facts.max_real_demand.local_time` | string | | That hour in Europe/Madrid with the zone, e.g. `04:00 CET`; presentation only |
| `facts.max_real_demand.demand_mw` | number | MW | The highest 5-minute `real` value (`max_demand_mw`) |
| `facts.min_real_demand.*` | | | Same three fields for the lowest 5-minute `real` value (`min_demand_mw`) |
| `facts.forecast_mae_mw` | number | MW | Mean absolute error of `forecasted` against `real`, on the hourly averages |
| `facts.forecast_wape_percent` | number | % | `Σ|real − forecasted| / Σ real × 100` (WAPE, not MAPE) |
| `facts.forecast_bias_mw` | number | MW | `mean(real − forecasted)`: positive = forecast too low (ADR-002 sign) |
| `summary` | string | | The LLM paragraph (English, at most 120 words asked) |
| `model_id` | string | | Configured Bedrock model or inference profile id (env `BEDROCK_MODEL_ID`), not one reported by Bedrock; in the local demo, the Ollama model name (env `OLLAMA_MODEL_NAME`, #42) |
| `prompt_version` | string | | `SummaryPrompt.VERSION`, e.g. `daily-summary-v4` |
| `unverified_numbers` | array of string | | Numbers in `summary` not found in the facts prompt, as written; empty when all match. A warning, never a failure |

All `facts.*` numbers are computed in Java at full precision; nothing is parsed back from `summary`. The LLM sees
them rounded (MW to whole units, WAPE to one decimal), and `unverified_numbers` checks the text against that
rounded prompt: by absolute value, with thousands commas removed, and with the parts of the date and of times
(`04:00`) counted as numbers of the facts.

**Load rules**
- One day per run; the store is written last and once, so a failed run leaves the previous file untouched. The
  bucket keeps no versions of it: a successful re-run replaces the previous summary for good.
- No lineage: the file stores no gold snapshot id. Re-running gold for a day must re-run insights for that day
  (see [gold.md, Load rules](gold.md#load-rules)).
- A future Athena table over these files must take `local_date` from the partition and not also declare it as a
  data column (unverified).
