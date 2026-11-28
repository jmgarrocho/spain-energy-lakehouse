package dev.spainenergy.insights.application;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class NumberCheckTest {

    private static final String FACTS = "Facts for 2025-01-15 (Europe/Madrid):\n"
            + "- Hours in the day: 24\n"
            + "- Peak real demand (highest 5-minute value): 21150 MW in the hour starting at 04:00 CET\n"
            + "- Forecast mean absolute error: 200 MW (1.0 % of the average real demand)\n"
            + "- Forecast bias (average real minus forecasted): +150 MW (the forecast was too low on average)\n";

    @Test
    void textUsingOnlyTheFactsHasNoUnverifiedNumbers() {
        String text = "On 2025-01-15, a 24-hour day, demand peaked at 21150 MW at 04:00 CET. "
                + "The forecast missed by 200 MW (1.0 %) and was 150 MW too low.";

        assertEquals(List.of(), NumberCheck.unverified(text, FACTS));
    }

    @Test
    void anInventedNumberIsReportedAsWritten() {
        String text = "Demand peaked at 21150 MW, 5.5 % above the 20,400 MW of the day before.";

        assertEquals(List.of("5.5", "20,400"), NumberCheck.unverified(text, FACTS));
    }

    @Test
    void thousandsSeparatorsAndTrailingZerosStillMatch() {
        assertEquals(List.of(), NumberCheck.unverified("Peak 21,150 MW, error 1 % (200.0 MW).", FACTS));
    }

    @Test
    void theSignIsIgnoredSoBiasMatchesEitherWay() {
        assertEquals(List.of(), NumberCheck.unverified("The bias was -150 MW, or +150 MW.", FACTS));
    }

    @Test
    void aRepeatedUnknownNumberIsReportedOnce() {
        assertEquals(List.of("99"), NumberCheck.unverified("99 MW, then 99 MW again.", FACTS));
    }

    @Test
    void anotherUnitIsReportedEvenWhenCorrect() {
        // Known limit, documented: 21.15 GW is the peak, but the check only compares numbers.
        assertEquals(List.of("21.15"), NumberCheck.unverified("The peak was 21.15 GW.", FACTS));
    }

    @Test
    void textWithoutNumbersHasNoUnverifiedNumbers() {
        assertEquals(List.of(), NumberCheck.unverified("Demand was steady all day.", FACTS));
    }
}
