# Silver layer

Typed, validated copies of bronze, at the source grain. Iceberg tables in the `silver` namespace of the
`lake` catalog (Glue Data Catalog on AWS, a Hadoop catalog on disk locally).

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
| `source_last_update` | timestamp | When REE last updated the series (`attributes.last-update`), UTC |

**Rows per day and series:** 288 (24 h), 276 (last Sunday of March, 23 h), 300 (last Sunday of October, 25 h).

**Load rules**
- A day is loaded only if every expected bronze dataset exists for it; otherwise the job fails.
- The whole day is validated before writing: known series, intervals inside the day's UTC bounds and on the
  5-minute grid, no null or duplicate keys, no null or negative demand, a valid `last-update`. Any problem fails
  the job and nothing is written.
- `MERGE INTO` on the keys: re-running a day updates values and never duplicates rows. Rows that disappear
  from a re-ingested bronze file are not deleted (REE returns whole days).
- Hourly aggregation belongs to gold (#7). Its hourly key must be UTC-based: `(local_date, local_hour)` is not
  unique on the October DST day.
