# Silver layer

Typed, validated copies of bronze, at the source grain. Iceberg tables in the `silver` namespace of the
`lake` catalog (Glue Data Catalog on AWS, a Hadoop catalog on disk locally). The `silver` Glue database is
created by CDK (#5), never by the jobs; the jobs create their own tables (`CREATE TABLE IF NOT EXISTS`).

## `silver.ree_demand`

National electricity demand from REE (`demanda/demanda-tiempo-real`), written by `BronzeToSilverJob`.

**Grain:** one row per `series` and 5-minute interval (`interval_start_utc`).
**Keys:** `(series, interval_start_utc)`, unique; the job merges on them.
**Partitioning:** `local_date` (one Spanish day per partition, so a re-run touches one partition).

| Column | Type | Description |
|---|---|---|
| `series` | string | `real`, `scheduled`, `forecasted`, `total_scheduled`, mapped from REE `included[].type` (`Real`, `Scheduled`, `Forecasted`, `Total scheduled`); any other type fails the job |
| `interval_start_utc` | timestamp | Start of the 5-minute interval, UTC |
| `local_date` | date | Day in Europe/Madrid |
| `local_hour` | int | Hour 0–23 in Europe/Madrid; hour 2 appears twice on the October DST day and not at all in March |
| `demand_mw` | double | Demand for the interval as published by REE, MW (non-negative); whether it is an average or an instantaneous reading is (unverified) |
| `source_last_update_utc` | timestamp | When REE last updated the series (`attributes.last-update`), UTC |

**Rows per day and series:** 288 (24 h), 276 (last Sunday of March, 23 h), 300 (last Sunday of October, 25 h).

**Load rules**
- A day is loaded only if every expected bronze dataset exists for it; otherwise the job fails.
- The whole day is validated before writing: known series and all four present (a missing series would
  otherwise be deleted by the merge), intervals inside the day's UTC bounds and on the
  5-minute grid, no null or duplicate keys, no null or negative demand, a valid `last-update`. Any problem fails
  the job and nothing is written.
- `MERGE INTO` on the keys: re-running a day updates values and never duplicates rows. Rows of that day that
  are no longer in the re-ingested bronze file are deleted (`WHEN NOT MATCHED BY SOURCE`), so the day in silver
  always equals the latest bronze. Other days are never touched.
- Assumption: bronze for the day does not change while the job runs (inside one Step Functions execution, ingestion
  runs first, never concurrently; two overlapping executions are not prevented, see `infra/CLAUDE.md`, #10). The validated rows are cached, not checkpointed, so if Spark loses them it re-reads bronze; a
  manual re-run overlapping an ingestion of the same day could write rows that were not validated.
- Hourly aggregation is in gold ([gold.md](gold.md)), keyed on the UTC hour: `(local_date, local_hour)` is not
  unique on the October DST day.

## `silver.load_audit`

Load control table: one row per successful load of a day, append-only, written by every job (silver and gold)
after its commit. It stays in the `silver` namespace to avoid a third Glue database: it is the lake's load log, not a
silver dataset. Lineage belongs to the load, not to each row (all rows of a day come from one bronze file and one run),
so it is kept here instead of being repeated in every silver row. It also keeps the history of every load, which
columns overwritten by `MERGE` could not, and survives Iceberg snapshot expiration.

**Grain:** one row per load (table, day, run). **Partitioning:** `table_name`.

| Column | Type | Description |
|---|---|---|
| `table_name` | string | Loaded table, e.g. `silver.ree_demand` |
| `local_date` | date | Loaded day in Europe/Madrid; joins to the table's `local_date` |
| `loaded_at_utc` | timestamp | Job start time, UTC |
| `bronze_path` | string | Bronze file read; null when the load read an Iceberg table. `s3://` on AWS; a local `file://` copy when the job runs outside AWS (local tests, the Floci spike #38), where `bronze_sha256` still identifies the bytes |
| `bronze_sha256` | string | SHA-256 of the bytes read. Bronze keys are overwritten on re-ingestion, so the path alone does not identify the version; the hash does. Null when the load read an Iceberg table |
| `source_table` | string | Iceberg table read, e.g. `silver.ree_demand` for gold loads; null for bronze loads |
| `source_snapshot_id` | bigint | Snapshot of `source_table` read (pinned with `VERSION AS OF`); null for bronze loads |
| `rows_written` | bigint | Rows of that day in the table after the load |
| `snapshot_id` | bigint | Iceberg snapshot created by the load (time travel: `VERSION AS OF`) |

Each row has either the bronze columns or the source columns. Joining `source_snapshot_id` to the `snapshot_id` of
the source table's audit rows walks the lineage back to bronze (see [gold.md](gold.md#lineage)).

The latest load of a day is the row with the greatest `loaded_at_utc` for that `table_name` and `local_date`.
Iceberg has no multi-table transactions: if the audit append fails after the silver commit, the day is in silver
without its audit row; re-running the day writes both again.

