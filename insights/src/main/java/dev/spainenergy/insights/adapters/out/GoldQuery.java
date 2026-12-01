package dev.spainenergy.insights.adapters.out;

import dev.spainenergy.domain.SpanishDay;
import java.time.format.DateTimeFormatter;

/**
 * The one SQL that reads a day of gold, shared by the Athena reader (AWS) and the Trino reader (local demo, #42), so
 * both engines run exactly the same text. It filters on {@code date_key}, the fact's partition column, so one
 * partition is scanned (see {@code docs/model/gold.md}). Column order is the contract of {@link GoldRows}.
 */
public final class GoldQuery {

    private static final String TEMPLATE = """
            SELECT to_iso8601(f.hour_start_utc) AS hour_start_utc, s.series_code, f.avg_demand_mw, f.min_demand_mw, f.max_demand_mw,
                   f.interval_count
            FROM gold.fact_demand_hourly f
            JOIN gold.dim_series s ON s.series_key = f.series_key
            WHERE f.date_key = %d AND s.series_code IN ('real', 'forecasted')
            ORDER BY f.hour_start_utc, s.series_code""";

    /** Number of columns the query returns, in the order {@link GoldRows} reads them. */
    public static final int COLUMNS = 6;

    private GoldQuery() {}

    /** The query for one Spanish day. */
    public static String sql(SpanishDay day) {
        // date_key is built from a validated date (digits only), so formatting it into the SQL is safe.
        int dateKey = Integer.parseInt(day.date().format(DateTimeFormatter.BASIC_ISO_DATE));
        return TEMPLATE.formatted(dateKey);
    }
}
