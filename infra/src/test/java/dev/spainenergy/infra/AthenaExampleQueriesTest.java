package dev.spainenergy.infra;

import static dev.spainenergy.infra.SqlText.comments;
import static dev.spainenergy.infra.SqlText.filtersDateKeyWithLiteral;
import static dev.spainenergy.infra.SqlText.has;
import static dev.spainenergy.infra.SqlText.normalized;
import static dev.spainenergy.infra.SqlText.readsFactOrView;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Story #13, criteria 2 to 5: the content of the example queries, checked as text (they first run at the demo run,
 * unverified until then). Definitions: {@code docs/model/gold.md} (view, lineage) and {@code docs/model/insights.md}
 * (MAE, WAPE, bias).
 */
class AthenaExampleQueriesTest {

    private static final List<String> SERIES = List.of("real", "scheduled", "forecasted", "total_scheduled");

    /** The two queries allowed to read without a {@code date_key} filter (criterion 4). */
    private static final Set<String> NO_PARTITION_FILTER = Set.of("files_per_partition", "lineage_bronze_to_gold");

    /** A column reference with an optional table alias. */
    private static final String COL = "(?:[a-z_]\\w*\\.)?";

    private static Map<String, AthenaQueries.Query> queries;

    @BeforeAll
    static void load() {
        queries =
                AthenaQueries.load().stream().collect(Collectors.toMap(AthenaQueries.Query::name, Function.identity()));
    }

    private static String sql(String name) {
        AthenaQueries.Query q = queries.get(name);
        assertTrue(q != null, "missing query " + name + "; found " + queries.keySet());
        return q.sql();
    }

    private static void assertHas(String name, String regex, String why) {
        assertTrue(has(sql(name), regex), name + ": " + why + " (/" + regex + "/ in: " + normalized(sql(name)) + ")");
    }

    // ---------------------------------------------------------------- criterion 2: the wide view

    @Test
    void wideViewIsCreateOrReplaceViewGoldDemandHourlyWide() {
        assertHas(
                "create_view_demand_hourly_wide",
                "^create or replace view \"?gold\"?\\.\"?demand_hourly_wide\"? as\\b",
                "must start with CREATE OR REPLACE VIEW gold.demand_hourly_wide AS");
    }

    @Test
    void wideViewHasOneRowPerUtcHourWithItsTimeColumns() {
        String view = "create_view_demand_hourly_wide";
        for (String col : List.of("hour_start_utc", "date_key", "local_hour", "utc_offset_minutes")) {
            assertHas(view, "select .*\\b" + col + "\\b.* from ", "must select " + col);
        }
        assertHas(view, "group by .*\\bhour_start_utc\\b", "must group by hour_start_utc (one row per UTC hour)");
    }

    @Test
    void wideViewHasOneAvgColumnPerSeriesByConditionalAggregation() {
        String view = "create_view_demand_hourly_wide";
        for (String series : SERIES) {
            // avg(CASE WHEN series_code = 'x' THEN avg_demand_mw END) AS x_mw, or avg(avg_demand_mw) FILTER (WHERE ...)
            String caseForm = "avg ?\\( ?case when " + COL + "series_code ?= ?'" + series + "' then " + COL
                    + "avg_demand_mw (?:else null )?end ?\\) as \"?" + series + "_mw\"?\\b";
            String filterForm = "avg ?\\( ?" + COL + "avg_demand_mw ?\\) filter ?\\( ?where " + COL
                    + "series_code ?= ?'" + series + "' ?\\) as \"?" + series + "_mw\"?\\b";
            assertTrue(
                    has(sql(view), caseForm) || has(sql(view), filterForm),
                    view + ": needs " + series + "_mw as the avg of avg_demand_mw for series_code '" + series + "'");
        }
    }

    @Test
    void wideViewForecastErrorIsRealMinusForecasted() {
        String view = "create_view_demand_hourly_wide";
        String onAliases = "\\breal_mw ?- ?" + COL + "forecasted_mw as \"?forecast_error_mw\"?\\b";
        String expanded = "avg ?\\( ?case when " + COL + "series_code ?= ?'real' then " + COL
                + "avg_demand_mw (?:else null )?end ?\\) ?- ?avg ?\\( ?case when " + COL
                + "series_code ?= ?'forecasted' then " + COL
                + "avg_demand_mw (?:else null )?end ?\\) as \"?forecast_error_mw\"?\\b";
        String filtered = "avg ?\\( ?" + COL + "avg_demand_mw ?\\) filter ?\\( ?where " + COL
                + "series_code ?= ?'real' ?\\) ?- ?avg ?\\( ?" + COL + "avg_demand_mw ?\\) filter ?\\( ?where "
                + COL + "series_code ?= ?'forecasted' ?\\) as \"?forecast_error_mw\"?\\b";

        assertTrue(
                has(sql(view), onAliases) || has(sql(view), expanded) || has(sql(view), filtered),
                view + ": forecast_error_mw must be real_mw - forecasted_mw: " + normalized(sql(view)));
        assertFalse(
                has(sql(view), "forecasted_mw ?- ?" + COL + "real_mw"),
                view + ": the sign is real - forecasted (positive = forecast too low)");
    }

    @Test
    void wideViewJoinsFactToDimSeriesOnSeriesKeyAndPivotsOnSeriesCode() {
        String view = "create_view_demand_hourly_wide";
        assertHas(view, "from (?:\"?gold\"?\\.)?\"?fact_demand_hourly\"?\\b", "must read the fact");
        assertHas(view, "join (?:\"?gold\"?\\.)?\"?dim_series\"?\\b", "must join dim_series");
        assertHas(view, "\\bon .*series_key ?= ?" + COL + "series_key\\b", "the join goes through series_key");
        for (String series : SERIES) {
            assertHas(view, COL + "series_code ?= ?'" + series + "'", "pivots " + series + " on series_code");
        }
    }

    @Test
    void wideViewNeverUsesHardCodedSeriesKeys() {
        String view = "create_view_demand_hourly_wide";
        assertFalse(has(sql(view), "series_key ?(=|<>|!=) ?\\d"), view + ": no series_key = <number>");
        assertFalse(has(sql(view), "series_key (not )?in ?\\( ?\\d"), view + ": no series_key IN (<numbers>)");
        assertFalse(has(sql(view), "\\d ?= ?" + COL + "series_key"), view + ": no <number> = series_key");
    }

    @Test
    void wideViewDoesNotFilterADay() {
        // The view covers every day; its readers filter on date_key (criterion 4).
        assertFalse(filtersDateKeyWithLiteral(sql("create_view_demand_hourly_wide")), "the view must not pin a day");
    }

    // ---------------------------------------------------------------- criterion 3: the DST daily profile

    @Test
    void dailyProfileFiltersTheDemoDay20261025() {
        assertHas("daily_profile", "\\bdate_key ?= ?'?20261025'?", "must filter date_key = 20261025");
    }

    @Test
    void dailyProfileOrdersByHourStartUtc() {
        assertHas("daily_profile", "order by " + COL + "hour_start_utc\\b(?! desc)", "must order by hour_start_utc");
        assertFalse(
                has(sql("daily_profile"), "order by " + COL + "local_hour\\b"),
                "daily_profile: ordering by local_hour would mix the two hour 2 rows");
    }

    @Test
    void dailyProfileSelectsLocalHourAndUtcOffsetMinutes() {
        assertHas("daily_profile", "select .*\\butc_offset_minutes\\b.* from ", "must select utc_offset_minutes");
        assertHas("daily_profile", "select .*\\blocal_hour\\b.* from ", "must select local_hour");
    }

    @Test
    void dailyProfileCommentStates25RowsWithHour2Twice() {
        String c = comments(sql("daily_profile")).toLowerCase();
        assertTrue(c.matches(".*\\b25\\b.*"), "the comment must state 25 rows on 2026-10-25: " + c);
        assertTrue(c.matches(".*\\bhour 2\\b.*"), "the comment must state that hour 2 appears twice: " + c);
        assertTrue(c.contains("utc_offset_minutes"), "the comment must say utc_offset_minutes tells them apart: " + c);
    }

    // ---------------------------------------------------------------- criterion 4: partition pruning

    @Test
    void everyQueryReadingTheFactOrTheViewFiltersOnDateKey() {
        for (AthenaQueries.Query q : AthenaQueries.load()) {
            boolean isViewDdl = has(q.sql(), "^create or replace view\\b");
            if (isViewDdl || NO_PARTITION_FILTER.contains(q.name()) || !readsFactOrView(q.sql())) {
                continue;
            }
            assertTrue(
                    filtersDateKeyWithLiteral(q.sql()),
                    q.name() + " reads the fact or the view, so it must filter date_key with a literal or a range: "
                            + normalized(q.sql()));
        }
    }

    @Test
    void partitionFilterCheckIsNotVacuous() {
        // These queries read rows of the fact or the view; if they stopped doing so the check above would pass empty.
        for (String name :
                List.of("daily_profile", "forecast_error_by_day", "weekday_vs_weekend", "timestamp_offset_check")) {
            assertTrue(readsFactOrView(sql(name)), name + " must read the fact or the view");
            assertTrue(filtersDateKeyWithLiteral(sql(name)), name + " must filter on date_key");
        }
    }

    @Test
    void onlyMetadataAndLineageQueriesSkipThePartitionFilter() {
        // The exceptions read no fact rows: $files is metadata, lineage reads silver.load_audit.
        assertFalse(readsFactOrView(sql("files_per_partition")), "files_per_partition reads only $files");
        assertFalse(readsFactOrView(sql("lineage_bronze_to_gold")), "lineage reads only silver.load_audit");
    }

    @Test
    void partitionFilterHelperRejectsFiltersThatDoNotPrune() {
        // Guard on the test helper itself: these do not prune date_key partitions.
        assertFalse(filtersDateKeyWithLiteral("SELECT * FROM fact_demand_hourly WHERE hour_start_utc > now()"));
        assertFalse(filtersDateKeyWithLiteral("SELECT * FROM fact_demand_hourly f JOIN dim_date d "
                + "ON f.date_key = d.date_key WHERE d.year = 2026"));
        assertFalse(filtersDateKeyWithLiteral("SELECT * FROM fact_demand_hourly -- WHERE date_key = 20261025"));
        // A quoted date fails in Athena: date_key is an int.
        assertFalse(filtersDateKeyWithLiteral("SELECT * FROM fact_demand_hourly WHERE date_key = '20261025'"));
        assertTrue(filtersDateKeyWithLiteral(
                "SELECT * FROM fact_demand_hourly WHERE f.date_key BETWEEN 20261001 AND " + "20261031"));
    }

    // ---------------------------------------------------------------- criterion 5: the rest of the example set

    @Test
    void forecastErrorByDayComputesMaeAsMeanAbsoluteRealMinusForecasted() {
        String diff = "(?:" + COL + "real_mw ?- ?" + COL + "forecasted_mw|" + COL + "forecast_error_mw)";
        assertHas(
                "forecast_error_by_day",
                "avg ?\\( ?abs ?\\( ?" + diff + " ?\\) ?\\) as \"?\\w*mae\\w*\"?",
                "MAE = avg(abs(real - forecasted))");
    }

    @Test
    void forecastErrorByDayComputesWapeAsSumAbsErrorOverSumRealTimes100() {
        String diff = "(?:" + COL + "real_mw ?- ?" + COL + "forecasted_mw|" + COL + "forecast_error_mw)";
        String sumAbs = "sum ?\\( ?abs ?\\( ?" + diff + " ?\\) ?\\)";
        String sumReal = "sum ?\\( ?" + COL + "real_mw ?\\)";
        // Σ|e| / Σ real, times 100 anywhere in the expression; nullif() around the divisor is allowed.
        assertHas(
                "forecast_error_by_day",
                sumAbs + " ?/ ?(?:nullif ?\\( ?)?" + sumReal,
                "WAPE = sum(abs(real - forecasted)) / sum(real) * 100 (not MAPE)");
        assertHas("forecast_error_by_day", "\\b100(?:\\.0+)?\\b", "WAPE is a percentage (* 100)");
        assertHas("forecast_error_by_day", " as \"?\\w*wape\\w*\"?", "needs a wape column");
        assertFalse(
                has(sql("forecast_error_by_day"), "avg ?\\( ?abs ?\\( ?[^)]*\\) ?/ ?" + COL + "real_mw"),
                "forecast_error_by_day: that is MAPE, the definition is WAPE");
    }

    @Test
    void forecastErrorByDayComputesSignedBiasAsMeanRealMinusForecasted() {
        String diff = "(?:" + COL + "real_mw ?- ?" + COL + "forecasted_mw|" + COL + "forecast_error_mw)";
        assertHas(
                "forecast_error_by_day",
                "avg ?\\( ?" + diff + " ?\\) as \"?\\w*bias\\w*\"?",
                "bias = avg(real - forecasted), signed");
        assertFalse(
                has(sql("forecast_error_by_day"), "forecasted_mw ?- ?" + COL + "real_mw"),
                "forecast_error_by_day: the sign is real - forecasted (positive = forecast too low)");
    }

    @Test
    void forecastErrorByDayGroupsByDay() {
        assertHas("forecast_error_by_day", "group by .*\\b(date_key|calendar_date)\\b", "one row per day");
    }

    @Test
    void weekdayVsWeekendJoinsDimDateAndGroupsByIsWeekend() {
        String name = "weekday_vs_weekend";
        assertHas(name, "join (?:\"?gold\"?\\.)?\"?dim_date\"?\\b", "must join dim_date");
        assertHas(name, "\\bon .*date_key ?= ?" + COL + "date_key\\b", "the join goes through date_key");
        assertHas(name, "group by .*\\bis_weekend\\b", "must group by dim_date.is_weekend");
        assertHas(name, "\\bavg ?\\(", "must average demand");
    }

    @Test
    void weekdayVsWeekendAveragesRealDemandOnly() {
        // Averaging the four series together would mix forecasts into "demand".
        String name = "weekday_vs_weekend";
        assertTrue(
                has(sql(name), COL + "series_code ?= ?'real'") || has(sql(name), "avg ?\\( ?" + COL + "real_mw ?\\)"),
                name + ": must average the real series (series_code = 'real' or the view's real_mw)");
    }

    @Test
    void lineageJoinsGoldAuditRowsToSilverAuditRowsBySnapshot() {
        String name = "lineage_bronze_to_gold";
        assertHas(
                name,
                "from \"?silver\"?\\.\"?load_audit\"? (?:as )?\\w+ (?:inner )?join \"?silver\"?\\.\"?load_audit\"?",
                "self-join of silver.load_audit, fully qualified (the saved query runs in database gold)");
        assertHas(
                name,
                COL + "snapshot_id ?= ?" + COL + "source_snapshot_id\\b|" + COL + "source_snapshot_id ?= ?" + COL
                        + "snapshot_id\\b",
                "silver snapshot_id = gold source_snapshot_id");
        assertHas(
                name,
                COL + "table_name ?= ?" + COL + "source_table\\b|" + COL + "source_table ?= ?" + COL + "table_name\\b",
                "silver table_name = gold source_table");
        assertHas(name, COL + "local_date ?= ?" + COL + "local_date\\b", "same local_date on both sides");
        assertHas(name, COL + "table_name ?= ?'gold\\.fact_demand_hourly'", "gold rows of the fact only");
        assertHas(name, "\\bbronze_path\\b", "must show the bronze file");
        assertHas(name, "\\bbronze_sha256\\b", "must show the bronze file hash");
    }

    @Test
    void forecastErrorByDayCountsCompleteHoursWithTheSummaryRule() {
        // insights.md: a day is complete when real and forecasted each have 12 values per hour (decided in #13).
        assertHas(
                "create_view_demand_hourly_wide",
                "case when s\\.series_code = 'real' then f\\.interval_count end\\) as real_interval_count",
                "the view must expose the real series' interval_count");
        assertHas(
                "create_view_demand_hourly_wide",
                "case when s\\.series_code = 'forecasted' then f\\.interval_count end\\) as forecasted_interval_count",
                "the view must expose the forecasted series' interval_count");
        assertHas(
                "forecast_error_by_day",
                "count_if ?\\( ?w\\.real_interval_count = 12 and w\\.forecasted_interval_count = 12 ?\\) as complete_hours",
                "complete_hours must use the summary's rule, not min_interval_count");
    }

    @Test
    void timestampOffsetCheckShowsEveryUtcHourOfTheDemoDay() {
        // One row per UTC hour, so the 25 instants of 2026-10-25 are visible (decided in #13).
        String name = "timestamp_offset_check";
        assertHas(name, "^select distinct\\b", "must fold the series of each hour with DISTINCT");
        assertTrue(!SqlText.normalized(sql(name)).contains(" limit "), name + ": must not cut the day with LIMIT");
        assertHas(name, "\\butc_offset_minutes\\b", "must show the offset that tells the two hour 2 rows apart");
    }

    @Test
    void filesPerPartitionCountsDataFilesOfTheFactFilesMetadataTable() {
        String name = "files_per_partition";
        assertTrue(
                sql(name).contains("\"fact_demand_hourly$files\""),
                name + ": must read the Iceberg metadata table \"fact_demand_hourly$files\" (quoted)");
        // Data files only (content = 0); delete files are counted apart, so data_files stays exact (decided in #13).
        assertHas(name, "count_if ?\\( ?content ?= ?0 ?\\) as data_files", "must count data files only");
        assertHas(name, "count_if ?\\( ?content ?<> ?0 ?\\) as delete_files", "must count delete files apart");
        assertHas(name, "group by .*\\bpartition\\b", "must count per partition");
    }

    @Test
    void timestampOffsetCheckFormatsHourStartUtcWithToIso8601() {
        assertHas(
                "timestamp_offset_check",
                "to_iso8601 ?\\( ?" + COL + "hour_start_utc ?\\)",
                "must show to_iso8601(hour_start_utc)");
    }
}
