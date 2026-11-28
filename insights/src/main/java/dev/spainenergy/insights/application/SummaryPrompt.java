package dev.spainenergy.insights.application;

import java.util.Locale;

/**
 * The prompt sent to the LLM, in two parts: fixed instructions ({@link #SYSTEM}, the system message) and the day's
 * facts ({@link #build}, the user message), and nothing else (no hourly rows). Keeping the instructions apart marks
 * the facts as data, not instructions (decided in #12). Deterministic: the same facts always give the same prompt.
 * Change {@link #VERSION} whenever either text changes.
 */
public final class SummaryPrompt {

    public static final String VERSION = "daily-summary-v4";

    /** The system message: what to write and the rules, the same every day. */
    public static final String SYSTEM = """
            You write the daily summary of electricity demand in peninsular Spain for a data platform.
            The user message holds the facts of one day. Use only those facts.
            Do not add any other number, cause, comparison or prediction.
            Write one paragraph in plain English, at most 120 words, without a title, lists or markdown.
            Keep the times exactly as given, with their zone (CET or CEST).
            """;

    /** The user message: the day's facts only. */
    public static String build(DailyFacts facts) {
        return "Facts for "
                + facts.day()
                + " (Europe/Madrid):\n"
                + "- Hours in the day: "
                + facts.hours()
                + "\n- Average real demand: "
                + mw(facts.averageReal().value())
                + "\n- Peak real demand (highest 5-minute value): "
                + mw(facts.peakReal().demand().value())
                + " in the hour starting at "
                + facts.peakReal().localTime()
                + "\n- Minimum real demand (lowest 5-minute value): "
                + mw(facts.minimumReal().demand().value())
                + " in the hour starting at "
                + facts.minimumReal().localTime()
                + "\n- Forecast mean absolute error: "
                + mw(facts.forecastMae().value())
                + " ("
                + String.format(Locale.ROOT, "%.1f %%", facts.forecastWapePercent())
                + " of the average real demand)\n"
                + "- Forecast bias (average real minus forecasted): "
                + signedMw(facts.forecastBiasMw())
                + " ("
                + biasMeaning(facts.forecastBiasMw())
                + ")\n";
    }

    /** Whole megawatts, no thousands separator: the precision a summary needs. */
    private static String mw(double value) {
        return String.format(Locale.ROOT, "%.0f MW", value);
    }

    /** Signed whole megawatts, e.g. {@code +150 MW}, {@code -80 MW}, {@code 0 MW}. */
    private static String signedMw(double value) {
        long rounded = Math.round(value);
        return (rounded > 0 ? "+" : "") + rounded + " MW";
    }

    private static String biasMeaning(double bias) {
        long rounded = Math.round(bias);
        if (rounded > 0) {
            return "the forecast was too low on average";
        }
        if (rounded < 0) {
            return "the forecast was too high on average";
        }
        return "no average bias";
    }

    private SummaryPrompt() {}
}
