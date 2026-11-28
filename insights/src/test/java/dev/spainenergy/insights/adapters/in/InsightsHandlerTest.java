package dev.spainenergy.insights.adapters.in;

import static dev.spainenergy.insights.testing.Fixtures.JAN_15;
import static dev.spainenergy.insights.testing.Fixtures.JUST_AFTER_MADRID_MIDNIGHT_JAN_16;
import static dev.spainenergy.insights.testing.Fixtures.KEY_JAN_15;
import static dev.spainenergy.insights.testing.Fixtures.completeJan15;
import static dev.spainenergy.insights.testing.Fixtures.empty;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.insights.application.SummarizeDay;
import dev.spainenergy.insights.testing.FakeGoldDemandReader;
import dev.spainenergy.insights.testing.FakeSummaryWriter;
import dev.spainenergy.insights.testing.InMemorySummaryStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class InsightsHandlerTest {

    private final FakeGoldDemandReader gold = new FakeGoldDemandReader().returning(completeJan15());
    private final FakeSummaryWriter llm = new FakeSummaryWriter().replyingWith("A calm day.");
    private final InMemorySummaryStore store = new InMemorySummaryStore();
    private final InsightsHandler handler =
            new InsightsHandler(new SummarizeDay(gold, llm, store, JUST_AFTER_MADRID_MIDNIGHT_JAN_16));

    private static Map<String, Object> event(String date) {
        Map<String, Object> event = new HashMap<>();
        event.put("date", date);
        return event;
    }

    // Criterion 1: {"date": "2025-01-15"} -> writes the summary and returns the key.

    @Test
    void summarisesDateFromEventAndReturnsKey() {
        Map<String, Object> result = handler.handleRequest(event("2025-01-15"), null);

        assertEquals("2025-01-15", result.get("date"));
        assertEquals(KEY_JAN_15, result.get("key"));
        assertEquals(List.of(JAN_15), gold.calls());
        assertTrue(store.objects().containsKey(KEY_JAN_15));
    }

    // Criterion 4: re-run overwrites.

    @Test
    void reRunForSameDateLeavesOneObject() {
        handler.handleRequest(event("2025-01-15"), null);
        handler.handleRequest(event("2025-01-15"), null);

        assertEquals(1, store.objects().size());
        assertEquals(2, store.putCount());
    }

    // Criterion 5: failures fail the invocation, nothing written.

    @Test
    void failsInvocationAndWritesNothingWhenGoldIsEmpty() {
        gold.returning(empty(JAN_15));

        assertThrows(RuntimeException.class, () -> handler.handleRequest(event("2025-01-15"), null));

        assertEquals(0, store.putCount());
    }

    @Test
    void failsInvocationAndWritesNothingWhenLlmFails() {
        llm.failingWith(new RuntimeException("Bedrock unavailable"));

        assertThrows(RuntimeException.class, () -> handler.handleRequest(event("2025-01-15"), null));

        assertEquals(0, store.putCount());
    }

    @Test
    void failsInvocationAndWritesNothingWhenLlmTextIsBlank() {
        llm.replyingWith("  ");

        assertThrows(RuntimeException.class, () -> handler.handleRequest(event("2025-01-15"), null));

        assertEquals(0, store.putCount());
    }

    // Criterion 6: no date -> yesterday in Spain; invalid date fails before any query.

    @Test
    void summarisesYesterdayInSpainWhenEventHasNoDate() {
        Map<String, Object> result = handler.handleRequest(new HashMap<>(), null);

        assertEquals("2025-01-15", result.get("date"));
        assertEquals(KEY_JAN_15, result.get("key"));
    }

    @Test
    void nullDateMeansYesterdayInSpain() {
        // Same contract as ingestion: the pipeline passes {"date": null} when its input has no dates.
        Map<String, Object> result = handler.handleRequest(event(null), null);

        assertEquals("2025-01-15", result.get("date"));
    }

    @Test
    void ignoresUnrelatedEventFieldsWhenNoDate() {
        Map<String, Object> event = new HashMap<>();
        event.put("source", "aws.scheduler");

        Map<String, Object> result = handler.handleRequest(event, null);

        assertEquals("2025-01-15", result.get("date"));
    }

    @Test
    void rejectsTodayInSpain() {
        assertRejectedBeforeAnyQuery("2025-01-16");
    }

    @Test
    void rejectsFutureDate() {
        assertRejectedBeforeAnyQuery("2025-03-01");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2025/01/15", "15-01-2025", "2025-01-15T00:00:00Z", "2025-13-01", "not-a-date", ""})
    void rejectsMalformedDate(String raw) {
        assertRejectedBeforeAnyQuery(raw);
    }

    private void assertRejectedBeforeAnyQuery(String raw) {
        assertThrows(IllegalArgumentException.class, () -> handler.handleRequest(event(raw), null), raw);
        assertTrue(gold.calls().isEmpty(), "gold must not be queried for " + raw);
        assertTrue(llm.prompts().isEmpty(), "LLM must not be called for " + raw);
        assertEquals(0, store.putCount(), "nothing must be written for " + raw);
    }
}
