-- Lineage of every gold load: the silver snapshot it read and the bronze file (and its SHA-256) behind it.
-- One join on silver.load_audit (docs/model/gold.md, Lineage). No date_key filter: the audit table is small.
SELECT
    g.local_date,
    g.loaded_at_utc AS gold_loaded_at_utc,
    g.snapshot_id AS gold_snapshot,
    s.snapshot_id AS silver_snapshot,
    s.bronze_path,
    s.bronze_sha256
FROM silver.load_audit g
JOIN silver.load_audit s
  ON s.table_name = g.source_table
 AND s.snapshot_id = g.source_snapshot_id
 AND s.local_date = g.local_date
WHERE g.table_name = 'gold.fact_demand_hourly'
ORDER BY g.local_date, g.loaded_at_utc
