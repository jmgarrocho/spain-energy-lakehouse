# ADR-002: Gold star schema: hourly UTC fact in long form

- Status: Accepted
- Date: 2026-11-28

## Context
Gold serves Athena (#13) and the insights Lambda (#11, #12). Silver holds REE demand at 5-minute grain for four
series (`real`, `scheduled`, `forecasted`, `total_scheduled`). We need an hourly fact, its key, and how the series
are laid out. The local hour is not a key: hour 2 repeats on the last Sunday of October (decided in #6).

## Options
1. **Long fact**: one row per UTC hour and series (`hour_start_utc`, `series_key`), with a `dim_series` dimension.
2. **Wide fact**: one row per UTC hour, one column per series (`real_mw`, `forecast_mw`, …).
3. Long fact with generated surrogate keys (sequence or hash) for `dim_date` and `dim_series`, instead of a
   `YYYYMMDD` smart key and fixed series keys.

## Decision
Option 1, with deterministic keys: `date_key = YYYYMMDD` and fixed `series_key` 1–4.
- A new REE series is a new `dim_series` row, not a schema change; avg/min/max/count are defined once.
- Deterministic keys make re-runs idempotent with a plain `MERGE` (no key lookup or sequence), the same in every
  environment. Generated keys add no value here: the natural keys never change.

The hour is `date_trunc('hour', interval_start_utc)` in a UTC session, so DST days have 23 or 25 distinct rows per
series; `local_hour` and `utc_offset_minutes` are presentation columns. The fact is partitioned by `date_key`
(identity), so a re-run rewrites one partition.
Docs: https://iceberg.apache.org/docs/latest/spark-writes/#merge-into, https://iceberg.apache.org/docs/latest/partitioning/

## Consequences
- Comparing series (forecast error = real − forecasted) needs conditional aggregation; a wide Athena view over the
  fact is planned in #13 for insights and the LLM summary.
- `date_key` is a smart key: it encodes the date, so it must never be reinterpreted (e.g. as a surrogate sequence).
- Dimensions are SCD Type 1 and every run rewrites them with `MERGE … UPDATE SET *` (same content, one snapshot per
  table per run, cleaned by `expire_snapshots`); a change condition was rejected because a forgotten column would
  silently stop updates. Gold runs one day at a time (#9).
- Daily `date_key` partitions are small (~96 rows); revisit in #13 if Athena scans show small-file cost, using
  partition evolution (https://iceberg.apache.org/docs/latest/evolution/#partition-evolution).
- Revisit if a consumer needs many cross-series measures at once (then materialise the wide form in gold).

## Update 2026-11-29 (#13)
The decision is unchanged. The wide view `gold.demand_hourly_wide` (#13) is for people querying Athena; insights
pivots in Java (decided in #12). Small files are measured at the demo run with the saved query `files_per_partition`
before any partition evolution (`docs/model/gold.md`).
