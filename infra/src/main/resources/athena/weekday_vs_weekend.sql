-- Average real demand on weekdays vs weekends, through dim_date (a star join on the fact).
-- The filter is on f.date_key, the partition column, so Athena prunes partitions; a filter on dim_date columns
-- only may scan the whole fact (join-based pruning in Athena is unverified). Change the range to the loaded days.
SELECT
    d.is_weekend,
    count(DISTINCT d.date_key) AS days,
    count(*) AS hours,
    avg(f.avg_demand_mw) AS avg_real_demand_mw,
    max(f.max_demand_mw) AS peak_real_demand_mw
FROM gold.fact_demand_hourly f
JOIN gold.dim_series s ON s.series_key = f.series_key
JOIN gold.dim_date d ON d.date_key = f.date_key
WHERE s.series_code = 'real'
  AND f.date_key BETWEEN 20260101 AND 20261231
GROUP BY d.is_weekend
ORDER BY d.is_weekend
