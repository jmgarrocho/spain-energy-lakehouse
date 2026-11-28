package dev.spainenergy.insights.application;

import static dev.spainenergy.insights.testing.Fixtures.JAN_15;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_AVERAGE_MW;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_MAE_MW;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_MIN_MW;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_PEAK_LOCAL;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_PEAK_MW;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_WAPE_PERCENT;
import static dev.spainenergy.insights.testing.Fixtures.JUST_AFTER_MADRID_MIDNIGHT_JAN_16;
import static dev.spainenergy.insights.testing.Fixtures.KEY_JAN_15;
import static dev.spainenergy.insights.testing.Fixtures.LATE_2025;
import static dev.spainenergy.insights.testing.Fixtures.completeJan15;
import static dev.spainenergy.insights.testing.Fixtures.completeMarch30;
import static dev.spainenergy.insights.testing.Fixtures.completeOctober26;
import static dev.spainenergy.insights.testing.Fixtures.empty;
import static dev.spainenergy.insights.testing.Fixtures.jan15Forecasted;
import static dev.spainenergy.insights.testing.Fixtures.jan15Real;
import static dev.spainenergy.insights.testing.Fixtures.series;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.insights.testing.FakeGoldDemandReader;
import dev.spainenergy.insights.testing.FakeSummaryWriter;
import dev.spainenergy.insights.testing.InMemorySummaryStore;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SummarizeDayTest {

    private static final double EPS = 1e-9;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final FakeGoldDemandReader gold = new FakeGoldDemandReader();
    private final FakeSummaryWriter llm = new FakeSummaryWriter();
    private final InMemorySummaryStore store = new InMemorySummaryStore();
    private final SummarizeDay useCase = new SummarizeDay(gold, llm, store, JUST_AFTER_MADRID_MIDNIGHT_JAN_16);

    // Criterion 1: complete day -> summary.json with facts, text, model id, prompt version; returns the key.

    @Test
    void writesSummaryJsonForCompleteDayAndReturnsKey() throws IOException {
        gold.returning(completeJan15());
        llm.replyingWith("Demand on 2025-01-15 averaged 20000 MW.");

        SummarizeDay.Result result = useCase.summarize(Optional.of("2025-01-15"));

        assertEquals(JAN_15, result.day());
        assertEquals(KEY_JAN_15, result.key());
        assertEquals(List.of(JAN_15), gold.calls());
        assertEquals(1, store.objects().size());
        JsonNode json = JSON.readTree(store.objects().get(KEY_JAN_15));
        assertEquals("2025-01-15", json.get("local_date").asText());
        JsonNode facts = json.get("facts");
        assertEquals(24, facts.get("hours_in_day").asInt());
        assertEquals(JAN_15_AVERAGE_MW, facts.get("avg_real_demand_mw").asDouble(), EPS);
        assertEquals(
                JAN_15_PEAK_MW, facts.get("max_real_demand").get("demand_mw").asDouble(), EPS);
        assertEquals(
                JAN_15_PEAK_LOCAL,
                facts.get("max_real_demand").get("local_time").asText());
        assertEquals(
                JAN_15_MIN_MW, facts.get("min_real_demand").get("demand_mw").asDouble(), EPS);
        assertEquals(JAN_15_MAE_MW, facts.get("forecast_mae_mw").asDouble(), EPS);
        assertEquals(JAN_15_WAPE_PERCENT, facts.get("forecast_wape_percent").asDouble(), EPS);
        assertEquals(
                "Demand on 2025-01-15 averaged 20000 MW.", json.get("summary").asText());
        assertEquals(FakeSummaryWriter.MODEL_ID, json.get("model_id").asText());
        assertEquals(SummaryPrompt.VERSION, json.get("prompt_version").asText());
    }

    @Test
    void storedJsonEqualsDailySummaryOfTheComputedFacts() {
        gold.returning(completeJan15());
        llm.replyingWith("text");

        useCase.summarize(Optional.of("2025-01-15"));

        DailySummary expected = new DailySummary(
                DailyFacts.from(completeJan15()), "text", FakeSummaryWriter.MODEL_ID, SummaryPrompt.VERSION, List.of());
        assertEquals(new String(expected.toJson()), new String(store.objects().get(KEY_JAN_15)));
    }

    // Decided in #12 (point 8, option b): numbers the LLM adds are recorded, never fail the run.

    @Test
    void numbersNotInTheFactsAreStoredAsUnverifiedAndTheSummaryIsStillWritten() throws IOException {
        gold.returning(completeJan15());
        llm.replyingWith("Demand peaked at 21150 MW, 5 % above the 20,400 MW of the day before.");

        SummarizeDay.Result result = useCase.summarize(Optional.of("2025-01-15"));

        assertEquals(List.of("20,400"), result.unverifiedNumbers());
        JsonNode json = new ObjectMapper().readTree(store.objects().get(KEY_JAN_15));
        assertEquals(1, json.get("unverified_numbers").size());
        assertEquals("20,400", json.get("unverified_numbers").get(0).asText());
        assertEquals(
                "Demand peaked at 21150 MW, 5 % above the 20,400 MW of the day before.",
                json.get("summary").asText());
    }

    @Test
    void summaryUsingOnlyTheFactsHasEmptyUnverifiedNumbers() throws IOException {
        gold.returning(completeJan15());
        llm.replyingWith("On 2025-01-15 demand averaged 20000 MW and peaked at 21150 MW at 04:00 CET.");

        SummarizeDay.Result result = useCase.summarize(Optional.of("2025-01-15"));

        assertEquals(List.of(), result.unverifiedNumbers());
        JsonNode json = new ObjectMapper().readTree(store.objects().get(KEY_JAN_15));
        assertTrue(json.get("unverified_numbers").isArray());
        assertEquals(0, json.get("unverified_numbers").size());
    }

    // Criterion 2: the LLM gets only the facts; stored numbers come from Java, never from the LLM text.

    @Test
    void llmReceivesExactlyThePromptBuiltFromTheFacts() {
        gold.returning(completeJan15());
        llm.replyingWith("text");

        useCase.summarize(Optional.of("2025-01-15"));

        assertEquals(List.of(SummaryPrompt.build(DailyFacts.from(completeJan15()))), llm.prompts());
        assertEquals(List.of(SummaryPrompt.SYSTEM), llm.systems());
    }

    @Test
    void storedNumbersComeFromJavaNotFromTheLlmText() throws IOException {
        gold.returning(completeJan15());
        llm.replyingWith("Peak 99999 MW at 13:00 CET, average 12345 MW, forecast error 42 MW (77 %).");

        useCase.summarize(Optional.of("2025-01-15"));

        JsonNode facts = JSON.readTree(store.objects().get(KEY_JAN_15)).get("facts");
        assertEquals(
                JAN_15_PEAK_MW, facts.get("max_real_demand").get("demand_mw").asDouble(), EPS);
        assertEquals(
                JAN_15_PEAK_LOCAL,
                facts.get("max_real_demand").get("local_time").asText());
        assertEquals(JAN_15_AVERAGE_MW, facts.get("avg_real_demand_mw").asDouble(), EPS);
        assertEquals(JAN_15_MAE_MW, facts.get("forecast_mae_mw").asDouble(), EPS);
        assertEquals(JAN_15_WAPE_PERCENT, facts.get("forecast_wape_percent").asDouble(), EPS);
    }

    // Criterion 3: DST days end to end.

    @Test
    void octoberDstDayIsSummarisedWith25HoursAndBothOffsets() throws IOException {
        SummarizeDay late = new SummarizeDay(gold, llm, store, LATE_2025);
        gold.returning(completeOctober26());
        llm.replyingWith("text");

        String key = late.summarize(Optional.of("2025-10-26")).key();

        assertEquals("insights/daily_summary/local_date=2025-10-26/summary.json", key);
        JsonNode facts = JSON.readTree(store.objects().get(key)).get("facts");
        assertEquals(25, facts.get("hours_in_day").asInt());
        assertEquals(
                "02:00 CEST", facts.get("max_real_demand").get("local_time").asText());
        assertEquals("02:00 CET", facts.get("min_real_demand").get("local_time").asText());
        assertTrue(llm.prompts().get(0).contains("02:00 CEST"));
    }

    @Test
    void marchDstDayIsSummarisedWith23Hours() throws IOException {
        SummarizeDay late = new SummarizeDay(gold, llm, store, LATE_2025);
        gold.returning(completeMarch30());
        llm.replyingWith("text");

        String key = late.summarize(Optional.of("2025-03-30")).key();

        JsonNode facts = JSON.readTree(store.objects().get(key)).get("facts");
        assertEquals(23, facts.get("hours_in_day").asInt());
        assertEquals(
                "03:00 CEST", facts.get("max_real_demand").get("local_time").asText());
    }

    // Criterion 4: re-run overwrites the same key.

    @Test
    void reRunOverwritesTheSameKeyWithOneObject() throws IOException {
        gold.returning(completeJan15());
        llm.replyingWith("first", "second");

        String first = useCase.summarize(Optional.of("2025-01-15")).key();
        String second = useCase.summarize(Optional.of("2025-01-15")).key();

        assertEquals(first, second);
        assertEquals(2, store.putCount());
        assertEquals(1, store.objects().size());
        assertEquals(
                "second",
                JSON.readTree(store.objects().get(KEY_JAN_15)).get("summary").asText());
    }

    // Criterion 5: no rows, incomplete real series, LLM failure or blank text -> fail, nothing written.

    @Test
    void failsAndWritesNothingWhenGoldHasNoRows() {
        gold.returning(empty(JAN_15));
        llm.replyingWith("must-not-be-used");

        assertThrows(IllegalStateException.class, () -> useCase.summarize(Optional.of("2025-01-15")));

        assertEquals(0, store.putCount());
        assertTrue(llm.prompts().isEmpty(), "LLM must not be called for an empty day");
    }

    @Test
    void failsAndWritesNothingWhenRealSeriesIsIncomplete() {
        gold.returning(series(JAN_15, Arrays.copyOf(jan15Real(), 23), jan15Forecasted()));
        llm.replyingWith("must-not-be-used");

        IllegalStateException e =
                assertThrows(IllegalStateException.class, () -> useCase.summarize(Optional.of("2025-01-15")));

        assertTrue(e.getMessage().contains("2025-01-15"), e.getMessage());
        assertEquals(0, store.putCount());
        assertTrue(llm.prompts().isEmpty(), "LLM must not be called for an incomplete day");
    }

    @Test
    void failsAndWritesNothingWhenLlmCallFails() {
        gold.returning(completeJan15());
        llm.failingWith(new RuntimeException("Bedrock throttled"));

        RuntimeException e = assertThrows(RuntimeException.class, () -> useCase.summarize(Optional.of("2025-01-15")));

        assertTrue(messageChain(e).contains("Bedrock throttled"), messageChain(e));
        assertEquals(0, store.putCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\n\t"})
    void failsAndWritesNothingWhenLlmReturnsBlankText(String blank) {
        gold.returning(completeJan15());
        llm.replyingWith(blank);

        assertThrows(IllegalStateException.class, () -> useCase.summarize(Optional.of("2025-01-15")));

        assertEquals(0, store.putCount());
    }

    @Test
    void failsAndWritesNothingWhenLlmReturnsNoText() {
        gold.returning(completeJan15());
        llm.replyingWithNullText();

        assertThrows(IllegalStateException.class, () -> useCase.summarize(Optional.of("2025-01-15")));

        assertEquals(0, store.putCount());
    }

    @Test
    void failsAndWritesNothingWhenGoldReadFails() {
        gold.failingWith(new RuntimeException("Athena query FAILED"));
        llm.replyingWith("must-not-be-used");

        assertThrows(RuntimeException.class, () -> useCase.summarize(Optional.of("2025-01-15")));

        assertEquals(0, store.putCount());
        assertTrue(llm.prompts().isEmpty());
    }

    @Test
    void failedRunDoesNotTouchAPreviousGoodSummary() {
        gold.returning(completeJan15());
        llm.replyingWith("good");
        useCase.summarize(Optional.of("2025-01-15"));
        byte[] good = store.objects().get(KEY_JAN_15);

        llm.replyingWith(" ");
        assertThrows(IllegalStateException.class, () -> useCase.summarize(Optional.of("2025-01-15")));

        assertEquals(1, store.putCount());
        assertEquals(new String(good), new String(store.objects().get(KEY_JAN_15)));
    }

    // Criterion 6: no date -> yesterday in Spain; invalid date fails before any query.

    @Test
    void summarisesYesterdayInSpainWhenNoDateGiven() {
        gold.returning(completeJan15());
        llm.replyingWith("text");

        SummarizeDay.Result result = useCase.summarize(Optional.empty());

        assertEquals(JAN_15, result.day());
        assertEquals(KEY_JAN_15, result.key());
        assertEquals(List.of(JAN_15), gold.calls());
    }

    @Test
    void summarisesYesterdayInSpainDuringSummerTime() {
        // 2025-07-16T00:30+02:00 in Madrid, 2025-07-15T22:30 in UTC.
        Clock clock = Clock.fixed(Instant.parse("2025-07-15T22:30:00Z"), ZoneOffset.UTC);
        SpanishDay july15 = SpanishDay.parse("2025-07-15");
        double[] values = new double[24];
        Arrays.fill(values, 20000);
        gold.returning(series(july15, values, values.clone()));
        llm.replyingWith("text");

        SummarizeDay.Result result = new SummarizeDay(gold, llm, store, clock).summarize(Optional.empty());

        assertEquals(july15, result.day());
        assertEquals("insights/daily_summary/local_date=2025-07-15/summary.json", result.key());
    }

    @Test
    void rejectsTodayInSpain() {
        assertRejectedBeforeAnyQuery("2025-01-16");
    }

    @Test
    void rejectsFutureDate() {
        assertRejectedBeforeAnyQuery("2025-02-01");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2025/01/15", "15-01-2025", "2025-01-15T00:00:00Z", "2025-02-30", "not-a-date", ""})
    void rejectsMalformedDateBeforeAnyQuery(String raw) {
        assertRejectedBeforeAnyQuery(raw);
    }

    private void assertRejectedBeforeAnyQuery(String raw) {
        gold.returning(completeJan15());
        llm.replyingWith("must-not-be-used");

        assertThrows(IllegalArgumentException.class, () -> useCase.summarize(Optional.of(raw)), raw);

        assertTrue(gold.calls().isEmpty(), "gold must not be queried for " + raw);
        assertTrue(llm.prompts().isEmpty(), "LLM must not be called for " + raw);
        assertEquals(0, store.putCount(), "nothing must be written for " + raw);
    }

    private static String messageChain(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            sb.append(c.getMessage()).append(" | ");
        }
        return sb.toString();
    }
}
