-- One day hour by hour in Spain local time: real vs forecasted demand. Needs the view (create_view_demand_hourly_wide).
-- 2026-10-25 is the 25-hour DST day: 25 rows, local hour 2 twice, first with utc_offset_minutes 120 (CEST)
-- and then 60 (CET). Ordering by hour_start_utc keeps them in real order; local_hour alone cannot.
-- The last Sunday of March has 23 rows (no hour 2). Change the date_key to see another day.
SELECT
    local_hour,
    utc_offset_minutes,
    hour_start_utc,
    hour_start_utc AT TIME ZONE 'Europe/Madrid' AS hour_start_local,
    real_mw,
    forecasted_mw,
    forecast_error_mw,
    min_interval_count
FROM gold.demand_hourly_wide
WHERE date_key = 20261025
ORDER BY hour_start_utc
