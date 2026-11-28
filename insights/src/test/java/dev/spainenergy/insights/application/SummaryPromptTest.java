package dev.spainenergy.insights.application;

import static dev.spainenergy.insights.testing.Fixtures.JAN_15;
import static dev.spainenergy.insights.testing.Fixtures.completeJan15;
import static dev.spainenergy.insights.testing.Fixtures.completeOctober26;
import static dev.spainenergy.insights.testing.Fixtures.jan15Forecasted;
import static dev.spainenergy.insights.testing.Fixtures.jan15Real;
import static dev.spainenergy.insights.testing.Fixtures.series;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Number format assumed: MW as plain digits without thousands separators (decimals allowed), followed by "MW";
 * the percentage followed by "%".
 */
class SummaryPromptTest {

    private final String prompt = SummaryPrompt.build(DailyFacts.from(completeJan15()));

    // Criterion 2: the LLM receives only the computed facts (no raw rows).

    @Test
    void promptContainsTheDateAndEveryComputedFact() {
        assertTrue(prompt.contains("2025-01-15"), prompt);
        assertMw(20000);
        assertMw(21150);
        assertMw(18850);
        assertMw(200);
        assertTrue(Pattern.compile("(?<![\\d.])1(\\.0+)?\\s?%").matcher(prompt).find(), prompt);
        assertTrue(prompt.contains("04:00 CET"), prompt);
        assertTrue(prompt.contains("09:00 CET"), prompt);
    }

    @Test
    void promptContainsNoRawHourlyRows() {
        // Non-extreme real values (hours 11 and 12 local are 19950 / 20050 ... see Fixtures) and forecast values.
        for (String raw : new String[] {"19950", "20050", "18950", "21050", "21350", "18650"}) {
            assertFalse(prompt.contains(raw), "raw value " + raw + " leaked into the prompt:\n" + prompt);
        }
        assertFalse(
                Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}")
                        .matcher(prompt)
                        .find(),
                "UTC row timestamps leaked into the prompt:\n" + prompt);
    }

    @Test
    void promptDependsOnlyOnFacts() {
        // Swap two non-extreme hours (real and forecast together): different rows, identical facts.
        double[] real = jan15Real();
        double[] forecasted = jan15Forecasted();
        swap(real, 0, 2);
        swap(forecasted, 0, 2);
        DailyFacts other = DailyFacts.from(series(JAN_15, real, forecasted));

        assertEquals(DailyFacts.from(completeJan15()), other);
        assertEquals(prompt, SummaryPrompt.build(other));
    }

    @Test
    void promptIsDeterministic() {
        assertEquals(prompt, SummaryPrompt.build(DailyFacts.from(completeJan15())));
    }

    @Test
    void instructionsAreInTheSystemMessageAndHoldNoFacts() {
        assertTrue(SummaryPrompt.SYSTEM.contains("Use only those facts"), SummaryPrompt.SYSTEM);
        assertFalse(SummaryPrompt.SYSTEM.contains("2025-01-15"), SummaryPrompt.SYSTEM);
        assertFalse(SummaryPrompt.SYSTEM.contains("MW"), SummaryPrompt.SYSTEM);
        assertFalse(prompt.contains("Use only"), "instructions leaked into the user message:\n" + prompt);
    }

    @Test
    void promptVersionIsSet() {
        assertTrue(SummaryPrompt.VERSION != null && !SummaryPrompt.VERSION.isBlank());
    }

    @Test
    void promptStatesTheSignedBiasAndWhatItMeans() {
        double[] real = jan15Real();
        double[] tooLow = real.clone();
        for (int i = 0; i < tooLow.length; i++) {
            tooLow[i] -= 150;
        }

        String biased = SummaryPrompt.build(DailyFacts.from(series(JAN_15, real, tooLow)));

        assertTrue(biased.contains("+150 MW"), biased);
        assertTrue(biased.contains("too low"), biased);
        assertTrue(prompt.contains("no average bias"), prompt);
    }

    // Criterion 3: the two October 02:00 hours are told apart in the prompt.

    @Test
    void octoberPromptShowsBothOffsetsOfThe0200Hour() {
        String october = SummaryPrompt.build(DailyFacts.from(completeOctober26()));

        assertTrue(october.contains("02:00 CEST"), october);
        assertTrue(Pattern.compile("02:00 CET\\b").matcher(october).find(), october);
        assertTrue(october.contains("2025-10-26"), october);
        // The hour count of the day is one of the facts: 25 must appear on its own, not only inside "2025".
        assertTrue(Pattern.compile("(?<!\\d)25(?!\\d)").matcher(october).find(), october);
    }

    private void assertMw(double value) {
        String digits = String.valueOf((long) value);
        Pattern pattern = Pattern.compile("(?<![\\d.])" + digits + "(\\.\\d+)?\\s?MW");
        assertTrue(pattern.matcher(prompt).find(), "expected " + digits + " MW in:\n" + prompt);
    }

    private static void swap(double[] values, int a, int b) {
        double tmp = values[a];
        values[a] = values[b];
        values[b] = tmp;
    }
}
