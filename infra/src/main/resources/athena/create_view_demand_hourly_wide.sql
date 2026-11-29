-- Creates the view gold.demand_hourly_wide: one row per UTC hour, one column per demand series. Run once by hand.
-- The fact is long (one row per series and hour, ADR-002); this pivots it by series_code, never by series_key.
-- A series missing for an hour leaves its column NULL. min_interval_count is the lowest interval_count of the hour
-- over the series present: 12 means every 5-minute value arrived. real_interval_count and
-- forecasted_interval_count are the two counts the daily summary checks (docs/model/insights.md).
-- forecast_error_mw = real - forecasted: positive means the forecast was too low (same sign as insights.md).
-- Filter on date_key: the fact is partitioned by it, so Athena then reads one partition per day.
-- If Athena refuses the timestamp with time zone column in a view, see the demo checklist in infra/CLAUDE.md.
CREATE OR REPLACE VIEW gold.demand_hourly_wide AS
SELECT
    f.hour_start_utc,
    f.date_key,
    f.local_hour,
    f.utc_offset_minutes,
    avg(CASE WHEN s.series_code = 'real' THEN f.avg_demand_mw END) AS real_mw,
    avg(CASE WHEN s.series_code = 'scheduled' THEN f.avg_demand_mw END) AS scheduled_mw,
    avg(CASE WHEN s.series_code = 'forecasted' THEN f.avg_demand_mw END) AS forecasted_mw,
    avg(CASE WHEN s.series_code = 'total_scheduled' THEN f.avg_demand_mw END) AS total_scheduled_mw,
    avg(CASE WHEN s.series_code = 'real' THEN f.avg_demand_mw END)
        - avg(CASE WHEN s.series_code = 'forecasted' THEN f.avg_demand_mw END) AS forecast_error_mw,
    min(f.interval_count) AS min_interval_count,
    max(CASE WHEN s.series_code = 'real' THEN f.interval_count END) AS real_interval_count,
    max(CASE WHEN s.series_code = 'forecasted' THEN f.interval_count END) AS forecasted_interval_count
FROM gold.fact_demand_hourly f
JOIN gold.dim_series s ON s.series_key = f.series_key
GROUP BY f.hour_start_utc, f.date_key, f.local_hour, f.utc_offset_minutes
