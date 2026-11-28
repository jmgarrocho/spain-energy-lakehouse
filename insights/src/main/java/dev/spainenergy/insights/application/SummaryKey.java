package dev.spainenergy.insights.application;

import dev.spainenergy.domain.SpanishDay;

/** S3 key of a day's summary. Derived from the Spanish date only, so a re-run overwrites the same object. */
public final class SummaryKey {

    public static String of(SpanishDay day) {
        return "insights/daily_summary/local_date=" + day + "/summary.json";
    }

    private SummaryKey() {}
}
