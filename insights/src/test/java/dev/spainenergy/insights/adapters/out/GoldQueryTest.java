package dev.spainenergy.insights.adapters.out;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.insights.adapters.out.athena.AthenaGoldReader;
import dev.spainenergy.insights.adapters.out.athena.FakeAthenaClient;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Story #42, criterion 3: one gold query shared by the Athena and Trino readers. It reads one {@code date_key}
 * partition of {@code fact_demand_hourly} and returns the six contract columns in order.
 */
class GoldQueryTest {

    private static final SpanishDay OCTOBER_25_2026 = SpanishDay.parse("2026-10-25");
    private static final SpanishDay JAN_15_2026 = SpanishDay.parse("2026-01-15");

    private static int occurrences(String text, String part) {
        int count = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + 1)) {
            count++;
        }
        return count;
    }

    @Test
    void readsOneDateKeyPartitionOfTheGoldFact() {
        String sql = GoldQuery.sql(OCTOBER_25_2026);

        assertTrue(sql.contains("fact_demand_hourly"), sql);
        assertTrue(sql.contains("date_key"), sql);
        assertEquals(1, occurrences(sql, "20261025"), "exactly one date_key partition: " + sql);
        assertTrue(sql.contains("'real'"), sql);
        assertTrue(sql.contains("'forecasted'"), sql);
    }

    @Test
    void differentDaysGiveDifferentPartitions() {
        String january = GoldQuery.sql(JAN_15_2026);

        assertTrue(january.contains("20260115"), january);
        assertNotEquals(january, GoldQuery.sql(OCTOBER_25_2026));
        assertEquals(january, GoldQuery.sql(SpanishDay.parse("2026-01-15")), "same day, same SQL");
    }

    @Test
    void selectsTheSixContractColumnsInIndexOrder() {
        String sql = GoldQuery.sql(JAN_15_2026);
        List<String> columns = List.of(
                "hour_start_utc", "series_code", "avg_demand_mw", "min_demand_mw", "max_demand_mw", "interval_count");

        int previous = -1;
        for (String column : columns) {
            int at = sql.indexOf(column);
            assertTrue(at > previous, column + " must come after the previous column in the SELECT: " + sql);
            previous = at;
        }
    }

    @Test
    void athenaGoldReaderRunsTheSharedQuery() {
        FakeAthenaClient athena = new FakeAthenaClient();

        new AthenaGoldReader(athena, "primary", null, Duration.ZERO, 5).read(OCTOBER_25_2026);

        assertEquals(GoldQuery.sql(OCTOBER_25_2026), athena.starts().get(0).queryString());
    }
}
