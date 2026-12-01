package dev.spainenergy.ingestion.adapters.in;

import static dev.spainenergy.ingestion.testing.Fixtures.DEMAND_KEY_2026_11_27;
import static dev.spainenergy.ingestion.testing.Fixtures.JUST_AFTER_MADRID_MIDNIGHT;
import static dev.spainenergy.ingestion.testing.Fixtures.reeBody;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.application.IngestReeDay;
import dev.spainenergy.ingestion.ports.ReeDataset;
import dev.spainenergy.ingestion.ports.SourceUnavailableException;
import dev.spainenergy.ingestion.testing.FakeReeDataSource;
import dev.spainenergy.ingestion.testing.FakeReeDataSource.Call;
import dev.spainenergy.ingestion.testing.InMemoryRawStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class IngestionHandlerTest {

    private final FakeReeDataSource source = new FakeReeDataSource();
    private final InMemoryRawStore store = new InMemoryRawStore();
    private final IngestionHandler handler =
            new IngestionHandler(new IngestReeDay(source, store, JUST_AFTER_MADRID_MIDNIGHT));

    private static Map<String, Object> event(String date) {
        Map<String, Object> event = new HashMap<>();
        event.put("date", date);
        return event;
    }

    // Criterion 1

    @Test
    void ingestsDateFromEventAndReturnsKeys() {
        byte[] body = reeBody("handler");
        source.respondingWith(body);

        Map<String, Object> result = handler.handleRequest(event("2026-11-27"), null);

        assertEquals("2026-11-27", result.get("date"));
        assertEquals(List.of(DEMAND_KEY_2026_11_27), result.get("keys"));
        assertEquals(List.of(new Call(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27"))), source.calls());
        assertArrayEquals(body, store.objects().get(DEMAND_KEY_2026_11_27));
    }

    // Criterion 2

    @Test
    void ingestsMadridYesterdayWhenEventHasNoDate() {
        source.respondingWith(reeBody("scheduled"));

        Map<String, Object> result = handler.handleRequest(new HashMap<>(), null);

        assertEquals("2026-11-27", result.get("date"));
        assertEquals(List.of(DEMAND_KEY_2026_11_27), result.get("keys"));
    }

    @Test
    void ignoresUnrelatedEventFieldsWhenNoDate() {
        source.respondingWith(reeBody("scheduler-payload"));
        Map<String, Object> event = new HashMap<>();
        // Not "source": since #4 that field selects REE or AEMET and an unknown value fails.
        event.put("detail-type", "Scheduled Event");

        Map<String, Object> result = handler.handleRequest(event, null);

        assertEquals("2026-11-27", result.get("date"));
    }

    // Criterion 3

    @Test
    void reRunForSameDateLeavesOneObjectWithLatestResponse() {
        byte[] latest = reeBody("latest");
        source.respondingWith(reeBody("old"), latest);

        handler.handleRequest(event("2026-11-27"), null);
        handler.handleRequest(event("2026-11-27"), null);

        assertEquals(1, store.objects().size());
        assertArrayEquals(latest, store.objects().get(DEMAND_KEY_2026_11_27));
    }

    // Criterion 4

    @Test
    void failsInvocationWhenReeUnavailableAndWritesNothing() {
        source.failingWith(new SourceUnavailableException("demand-real-time 2026-11-27 status 503"));

        RuntimeException e =
                assertThrows(RuntimeException.class, () -> handler.handleRequest(event("2026-11-27"), null));

        String messages = messageChain(e);
        assertTrue(messages.contains("demand-real-time"), messages);
        assertTrue(messages.contains("2026-11-27"), messages);
        assertTrue(messages.contains("503"), messages);
        assertEquals(0, store.putCount());
    }

    // Contract with the Step Functions pipeline (#9)

    @Test
    void nullDateMeansMadridYesterday() {
        // The pipeline passes {"date": null} when its input has no dates.
        source.respondingWith(reeBody("pipeline-default"));

        Map<String, Object> result = handler.handleRequest(event(null), null);

        assertEquals("2026-11-27", result.get("date"));
    }

    @Test
    void sourceUnavailableIsThrownUnwrappedSoThePipelineCanRetryIt() {
        // Step Functions retries on the error name, the class of the top-level exception.
        source.failingWith(new SourceUnavailableException("demand-real-time 2026-11-27 status 503"));

        assertThrows(SourceUnavailableException.class, () -> handler.handleRequest(event("2026-11-27"), null));
        assertEquals(
                "dev.spainenergy.ingestion.ports.SourceUnavailableException",
                SourceUnavailableException.class.getName(),
                "The pipeline retries this name: update DailyPipeline.SLOW_RETRY_ERRORS if the class moves");
    }

    // Criterion 5

    @Test
    void rejectsTodayInMadrid() {
        assertRejectedWithoutSideEffects("2026-11-28");
    }

    @Test
    void rejectsFutureDate() {
        assertRejectedWithoutSideEffects("2026-12-01");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026/11/27", "27-11-2026", "2026-11-27T00:00:00Z", "not-a-date", ""})
    void rejectsMalformedDate(String raw) {
        assertRejectedWithoutSideEffects(raw);
    }

    private void assertRejectedWithoutSideEffects(String raw) {
        source.respondingWith(reeBody("must-not-be-used"));
        assertThrows(IllegalArgumentException.class, () -> handler.handleRequest(event(raw), null), raw);
        assertTrue(source.calls().isEmpty(), "REE must not be called for " + raw);
        assertEquals(0, store.putCount(), "S3 must not be called for " + raw);
    }

    private static String messageChain(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            sb.append(c.getMessage()).append(" | ");
        }
        return sb.toString();
    }
}
