package dev.spainenergy.insights.application;

import static dev.spainenergy.insights.testing.Fixtures.JAN_15;
import static dev.spainenergy.insights.testing.Fixtures.KEY_JAN_15;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.spainenergy.domain.SpanishDay;
import org.junit.jupiter.api.Test;

class SummaryKeyTest {

    // Criterion 1: key layout.

    @Test
    void keyIsDatePartitionedSummaryJson() {
        assertEquals(KEY_JAN_15, SummaryKey.of(JAN_15));
    }

    // Criterion 4: same date, same key.

    @Test
    void sameDayAlwaysGivesSameKey() {
        assertEquals(SummaryKey.of(SpanishDay.parse("2025-10-26")), SummaryKey.of(SpanishDay.parse("2025-10-26")));
    }

    @Test
    void keyUsesTheSpanishDateNotUtc() {
        // 2025-10-26 starts at 2025-10-25T22:00Z; the key must still say 2025-10-26.
        assertEquals(
                "insights/daily_summary/local_date=2025-10-26/summary.json",
                SummaryKey.of(SpanishDay.parse("2025-10-26")));
    }
}
