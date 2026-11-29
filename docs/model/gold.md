# Gold layer

A Kimball star schema for analytics (Athena, #13) and the insights Lambda (#11, #12), written by `SilverToGoldJob`
from `silver.ree_demand`. Iceberg tables in the `gold` namespace of the `lake` catalog; the `gold` Glue database is
created by CDK (#5), never by the job. Design decisions: [ADR-002](../adr/0002-gold-star-schema-hourly-utc-fact-in-long-form.md).

```
dim_date (date_key) ──< fact_demand_hourly >── dim_series (series_key)
```

All timestamps are UTC, stored as Iceberg `timestamptz` (Spark `TIMESTAMP`); Athena engine v3 reads them as
`timestamp(6) with time zone` (unverified, checked in #13).

## `gold.fact_demand_hourly`

**Grain:** one row per series and UTC hour.
**Keys:** `(hour_start_utc, series_key)`, unique; the job merges on them.
**Partitioning:** `date_key` (identity; one Spanish day per partition, so a re-run touches one partition).
Queries should filter on `date_key` or join `dim_date`: a filter on `hour_start_utc` alone does not prune partitions.
Daily partitions are small (~96 rows); at ~35,000 rows a year that is accepted. Revisit in #13 if Athena scans show
small-file cost: Iceberg partition evolution changes the spec without rewriting data
(https://iceberg.apache.org/docs/latest/evolution/#partition-evolution).

| Column | Type | Description |
|---|---|---|
| `hour_start_utc` | timestamp | Start of the UTC hour: `date_trunc('hour', interval_start_utc)` |
| `series_key` | int | FK to `dim_series` |
| `date_key` | int | FK to `dim_date`: the Spanish day the hour belongs to |
| `local_hour` | int | Hour 0–23 in Europe/Madrid; presentation only (2 appears twice on the October DST day) |
| `utc_offset_minutes` | int | Europe/Madrid offset for the hour: 60 (CET) or 120 (CEST); tells the two October hour 2 rows apart |
| `avg_demand_mw` | double | Mean of the hour's 5-minute values, MW |
| `min_demand_mw` | double | Lowest 5-minute value, MW |
| `max_demand_mw` | double | Highest 5-minute value, MW |
| `interval_count` | int | 5-minute values in the hour: 12 when complete. Never padded; completeness is checked by Deequ (#8) |

**Rows per day and series:** 24, 23 (last Sunday of March) or 25 (last Sunday of October).

`energy_mwh` is not stored: it needs to know whether REE values are average power or instantaneous readings
(unverified, see `silver.md`).

## `gold.dim_date`

**Grain:** one Spanish calendar day. **Key:** `date_key`. Written for each loaded day. Not partitioned (one row a day).
**SCD:** Type 1 (`MERGE` overwrites, no history); the attributes are derived from the date, so they never change.

| Column | Type | Description |
|---|---|---|
| `date_key` | int | `YYYYMMDD`, deterministic smart key |
| `calendar_date` | date | Day in Europe/Madrid |
| `year`, `quarter`, `month`, `day_of_month` | int | Calendar parts |
| `day_of_week` | int | ISO: 1 = Monday … 7 = Sunday |
| `is_weekend` | boolean | Saturday or Sunday |
| `hours_in_day` | int | 23, 24 or 25 |

## `gold.dim_series`

**Grain:** one REE demand series. **Key:** `series_key` (fixed). Static list in `GoldDemandTransform.SERIES`.
**SCD:** Type 1 (a renamed series overwrites its name, no history).

| `series_key` | `series_code` | `series_name` | `is_actual` |
|---|---|---|---|
| 1 | `real` | Real demand | true |
| 2 | `scheduled` | Scheduled demand | false |
| 3 | `forecasted` | Forecasted demand | false |
| 4 | `total_scheduled` | Total scheduled demand | false |

`series_code` equals the silver `series` value. The exact difference between `scheduled` and `total_scheduled` in
REE is (unverified), so the names stay neutral.

## Load rules
- One day per run. Silver is read `VERSION AS OF` the snapshot of the day's latest audited silver load (latest
  `silver.load_audit` row for `silver.ree_demand` and the day), not silver's current snapshot, which may come from
  another day's load. Other days' loads never touch the day's partition, so the data is the same, and the whole run
  and its audit row refer to one silver load.
- A day with no silver rows, no audited silver load, or no silver table fails the job before any write, so gold is
  never wiped by a missing silver day. A silver load whose audit append failed is fixed by re-running silver.
- `MERGE INTO` on the keys for every table. In the fact, rows of the day that are no longer in silver are deleted
  (`WHEN NOT MATCHED BY SOURCE AND date_key = …`), so the day in gold always equals the latest silver. Other days are
  never touched. Series are never deleted from `dim_series`.
- Every run rewrites `dim_series` and `dim_date` (`WHEN MATCHED THEN UPDATE SET *`, copy-on-write) even when their
  content is identical, so each run adds a snapshot per table. The content stays the same, so re-runs are idempotent;
  old snapshots are cleaned with `expire_snapshots`, which silver and the fact need anyway. A change condition was
  rejected: forgetting a new column in it would silently stop Type 1 updates.
- One gold run at a time: runs for different days commit to the same dimension tables, so the orchestration (#9)
  must not run gold days in parallel. One execution runs its days one at a time; two overlapping executions are
  not prevented (accepted in #10): one of them fails a dimension commit and sends the alert.
- Order: `dim_series`, `dim_date`, fact, audit row. Iceberg commits are atomic per table only; if a later step fails,
  re-running the day writes everything again.
- Silver revised after gold ran needs a gold re-run. Step Functions runs both layers for a day only with
  `transform: true` (#10); the daily schedule runs ingestion only, so a re-ingested (revised) bronze day reaches
  silver and gold only through a manual transform run.
- A gold re-run for a day must re-run insights for that day too: the daily summary (#12) stores no gold snapshot
  id, so a summary built before the re-run is stale and nothing else would tell (decided in #12).

## Consumers
- **insights daily summary (#12):** reads `fact_demand_hourly` joined to `dim_series` for `series_code IN ('real',
  'forecasted')` and one `date_key` (one partition), columns `hour_start_utc`, `avg_demand_mw`, `min_demand_mw`,
  `max_demand_mw` and `interval_count`. It pivots the two series in Java rather than through a wide view (ADR-002)
  and fails unless both series have one row per hour of the day with `interval_count = 12`. Output:
  [insights.md](insights.md).

## Lineage
Each successful run appends one row to [`silver.load_audit`](silver.md#silverload_audit) with
`table_name = 'gold.fact_demand_hourly'`, `source_table = 'silver.ree_demand'` and `source_snapshot_id` = the silver
snapshot read. That snapshot is the `snapshot_id` of the day's silver audit row, which holds the bronze file and its
SHA-256, so bronze → silver → gold is one join:

```sql
SELECT g.local_date, g.snapshot_id AS gold_snapshot, s.snapshot_id AS silver_snapshot, s.bronze_path, s.bronze_sha256
FROM silver.load_audit g
JOIN silver.load_audit s
  ON s.table_name = g.source_table AND s.snapshot_id = g.source_snapshot_id AND s.local_date = g.local_date
WHERE g.table_name = 'gold.fact_demand_hourly'
```

Reading the pinned snapshot needs it to exist: if silver snapshots are expired before gold runs, re-run silver for
the day.
