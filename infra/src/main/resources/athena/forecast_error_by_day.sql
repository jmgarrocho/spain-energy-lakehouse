-- Forecast error per day: MAE, WAPE and signed bias of forecasted vs real demand. Needs the view.
-- Same definitions as the daily summary (docs/model/insights.md), on the hourly averages:
--   MAE = mean(|real - forecasted|), WAPE = sum(|real - forecasted|) / sum(real) * 100,
--   bias = mean(real - forecasted) (positive = forecast too low).
-- Only hours with both series count. Unlike the summary, an incomplete day is not rejected: compare
-- hours_compared with hours_in_day, and complete_hours with both. complete_hours uses the summary's rule:
-- real and forecasted each with 12 values in the hour (the other two series do not matter).
SELECT
    w.date_key,
    d.hours_in_day,
    count(*) AS hours_compared,
    count_if(w.real_interval_count = 12 AND w.forecasted_interval_count = 12) AS complete_hours,
    avg(abs(w.forecast_error_mw)) AS mae_mw,
    sum(abs(w.forecast_error_mw)) / nullif(sum(w.real_mw), 0) * 100 AS wape_percent,
    avg(w.forecast_error_mw) AS bias_mw
FROM gold.demand_hourly_wide w
JOIN gold.dim_date d ON d.date_key = w.date_key
WHERE w.date_key BETWEEN 20261001 AND 20261031
  AND w.forecast_error_mw IS NOT NULL
GROUP BY w.date_key, d.hours_in_day
ORDER BY w.date_key
