-- Checks how Athena reads gold timestamps: to_iso8601 must end in Z or +00:00, which AthenaGoldReader (#12) requires.
-- athena_type shows the type Athena maps the Iceberg timestamptz column to (gold.md says unverified).
-- One row per UTC hour of the 25-hour DST day 2026-10-25: 25 rows, local hour 2 twice (00:00Z with offset 120,
-- then 01:00Z with offset 60). DISTINCT folds the four series of each hour into one row.
SELECT DISTINCT
    f.hour_start_utc,
    to_iso8601(f.hour_start_utc) AS hour_start_utc_iso,
    typeof(f.hour_start_utc) AS athena_type,
    f.local_hour,
    f.utc_offset_minutes
FROM gold.fact_demand_hourly f
WHERE f.date_key = 20261025
ORDER BY f.hour_start_utc
