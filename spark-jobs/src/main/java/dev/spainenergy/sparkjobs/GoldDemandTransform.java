package dev.spainenergy.sparkjobs;

import static org.apache.spark.sql.functions.avg;
import static org.apache.spark.sql.functions.col;
import static org.apache.spark.sql.functions.count;
import static org.apache.spark.sql.functions.date_trunc;
import static org.apache.spark.sql.functions.from_utc_timestamp;
import static org.apache.spark.sql.functions.hour;
import static org.apache.spark.sql.functions.lit;
import static org.apache.spark.sql.functions.max;
import static org.apache.spark.sql.functions.min;
import static org.apache.spark.sql.functions.when;

import dev.spainenergy.domain.SpanishDay;
import java.sql.Date;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import org.apache.spark.sql.Column;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.RowFactory;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructType;

/**
 * Silver demand to the gold star schema: {@code dim_date}, {@code dim_series} and {@code fact_demand_hourly}.
 * The fact's hour is the UTC hour ({@code date_trunc('hour', interval_start_utc)}), never the local hour, so the
 * repeated hour 2 of the October DST day stays two rows. Spain local hour and UTC offset are presentation columns.
 */
public final class GoldDemandTransform {

    private static final String MADRID = SpanishDay.ZONE.getId();

    /** One REE series in {@code dim_series}. The key is fixed so it never changes between runs or environments. */
    public record Series(int key, String code, String name, boolean actual) {
        public Series {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(name, "name");
        }
    }

    /** Every series silver can hold ({@link SilverDemandTransform#SERIES}), with its fixed key. */
    public static final List<Series> SERIES = List.of(
            new Series(1, "real", "Real demand", true),
            new Series(2, "scheduled", "Scheduled demand", false),
            new Series(3, "forecasted", "Forecasted demand", false),
            new Series(4, "total_scheduled", "Total scheduled demand", false));

    static final StructType DIM_DATE_SCHEMA = new StructType()
            .add("date_key", DataTypes.IntegerType, false)
            .add("calendar_date", DataTypes.DateType, false)
            .add("year", DataTypes.IntegerType, false)
            .add("quarter", DataTypes.IntegerType, false)
            .add("month", DataTypes.IntegerType, false)
            .add("day_of_month", DataTypes.IntegerType, false)
            .add("day_of_week", DataTypes.IntegerType, false)
            .add("is_weekend", DataTypes.BooleanType, false)
            .add("hours_in_day", DataTypes.IntegerType, false);

    static final StructType DIM_SERIES_SCHEMA = new StructType()
            .add("series_key", DataTypes.IntegerType, false)
            .add("series_code", DataTypes.StringType, false)
            .add("series_name", DataTypes.StringType, false)
            .add("is_actual", DataTypes.BooleanType, false);

    private GoldDemandTransform() {}

    /** Smart key {@code YYYYMMDD}: deterministic, so a re-run produces the same key, and readable in queries. */
    public static int dateKey(SpanishDay day) {
        LocalDate d = day.date();
        return d.getYear() * 10_000 + d.getMonthValue() * 100 + d.getDayOfMonth();
    }

    /** The one {@code dim_date} row for the day. {@code day_of_week} is ISO: 1 = Monday … 7 = Sunday. */
    public static Dataset<Row> dimDate(SparkSession spark, SpanishDay day) {
        LocalDate d = day.date();
        DayOfWeek dow = d.getDayOfWeek();
        Row row = RowFactory.create(
                dateKey(day),
                Date.valueOf(d),
                d.getYear(),
                (d.getMonthValue() - 1) / 3 + 1,
                d.getMonthValue(),
                d.getDayOfMonth(),
                dow.getValue(),
                dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY,
                day.hours());
        return spark.createDataFrame(List.of(row), DIM_DATE_SCHEMA);
    }

    /** The static {@code dim_series} rows. */
    public static Dataset<Row> dimSeries(SparkSession spark) {
        List<Row> rows = SERIES.stream()
                .map(s -> RowFactory.create(s.key(), s.code(), s.name(), s.actual()))
                .toList();
        return spark.createDataFrame(rows, DIM_SERIES_SCHEMA);
    }

    /**
     * Silver rows of one day to {@code fact_demand_hourly}: one row per series and UTC hour. Columns:
     * hour_start_utc, series_key, date_key, local_hour, utc_offset_minutes, avg_demand_mw, min_demand_mw,
     * max_demand_mw, interval_count. An hour with missing intervals keeps its real {@code interval_count}.
     * A series without a key gets a null {@code series_key}, which the job rejects.
     */
    public static Dataset<Row> factHourly(Dataset<Row> silverDay, SpanishDay day) {
        // The session time zone is UTC (SparkSessions), so date_trunc truncates to the UTC hour.
        Column hourStart = col("hour_start_utc");
        // from_utc_timestamp gives Madrid wall-clock time; its distance to the UTC instant is the offset.
        Column local = from_utc_timestamp(hourStart, MADRID);
        return silverDay
                .groupBy(
                        col("series"),
                        date_trunc("hour", col("interval_start_utc")).as("hour_start_utc"))
                .agg(
                        avg("demand_mw").as("avg_demand_mw"),
                        min("demand_mw").as("min_demand_mw"),
                        max("demand_mw").as("max_demand_mw"),
                        count(lit(1)).cast("int").as("interval_count"))
                .select(
                        hourStart,
                        seriesKey(col("series")).as("series_key"),
                        lit(dateKey(day)).as("date_key"),
                        hour(local).as("local_hour"),
                        local.cast("long")
                                .minus(hourStart.cast("long"))
                                .divide(60)
                                .cast("int")
                                .as("utc_offset_minutes"),
                        col("avg_demand_mw"),
                        col("min_demand_mw"),
                        col("max_demand_mw"),
                        col("interval_count"));
    }

    private static Column seriesKey(Column code) {
        Column key = lit(null).cast("int");
        for (Series s : SERIES) {
            key = when(code.equalTo(s.code()), s.key()).otherwise(key);
        }
        return key;
    }
}
