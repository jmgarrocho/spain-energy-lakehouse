package dev.spainenergy.sparkjobs;

import static org.apache.spark.sql.functions.col;
import static org.apache.spark.sql.functions.explode;

import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.types.ArrayType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructType;

/**
 * Reads one REE demand file from bronze with an explicit schema (never inferred) and flattens it to one row per
 * series and 5-minute value. Columns: {@code series_type}, {@code last_update}, {@code value}, {@code datetime}
 * (all as REE sends them; parsing happens in {@link SilverDemandTransform}).
 * Shape: {@code {"data": {...}, "included": [{"type": "Real", "attributes": {"last-update": "...",
 * "values": [{"value": 23921, "percentage": 0.25, "datetime": "2026-10-25T00:00:00.000+02:00"}]}}]}}.
 */
public final class ReeDemandReader {

    static final StructType VALUE = new StructType()
            .add("value", DataTypes.DoubleType)
            .add("percentage", DataTypes.DoubleType)
            .add("datetime", DataTypes.StringType);

    static final StructType SCHEMA = new StructType()
            .add(
                    "included",
                    new ArrayType(
                            new StructType()
                                    .add("type", DataTypes.StringType)
                                    .add(
                                            "attributes",
                                            new StructType()
                                                    .add("title", DataTypes.StringType)
                                                    .add("last-update", DataTypes.StringType)
                                                    .add("values", new ArrayType(VALUE, true))),
                            true));

    private ReeDemandReader() {}

    public static Dataset<Row> read(SparkSession spark, String path) {
        Dataset<Row> raw = spark.read()
                .schema(SCHEMA)
                // One JSON document per file; FAILFAST makes a malformed file an error instead of a null row.
                .option("multiLine", "true")
                .option("mode", "FAILFAST")
                .json(path);
        return raw.select(explode(col("included")).as("series"))
                .select(
                        col("series.type").as("series_type"),
                        col("series.attributes.last-update").as("last_update"),
                        explode(col("series.attributes.values")).as("v"))
                .select(
                        col("series_type"),
                        col("last_update"),
                        col("v.value").as("value"),
                        col("v.datetime").as("datetime"));
    }
}
