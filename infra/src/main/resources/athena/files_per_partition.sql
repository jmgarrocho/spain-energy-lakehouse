-- Data files per daily partition of gold.fact_demand_hourly, from the Iceberg $files metadata table.
-- Expected: 1 data file per day (measured locally in #10). Many small files per day would make Athena slower and
-- dearer per row; then consider Iceberg partition evolution (docs/model/gold.md). Reads metadata, not data.
-- $files lists delete files too (content 1 or 2). Gold is copy-on-write today, so delete_files should be 0;
-- a non-zero count means merge-on-read leftovers to compact. If Athena has no content column (unverified),
-- drop the two count_if columns.
SELECT
    "partition",
    count_if(content = 0) AS data_files,
    count_if(content <> 0) AS delete_files,
    sum(CASE WHEN content = 0 THEN record_count END) AS row_count,
    sum(file_size_in_bytes) AS total_bytes
FROM "gold"."fact_demand_hourly$files"
GROUP BY "partition"
ORDER BY data_files DESC
