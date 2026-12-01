package dev.spainenergy.ingestion.adapters.in;

import static dev.spainenergy.ingestion.testing.Fixtures.AEMET_KEY_2026_10_20;
import static dev.spainenergy.ingestion.testing.Fixtures.DEMAND_KEY_2026_11_27;
import static dev.spainenergy.ingestion.testing.Fixtures.JUST_AFTER_MADRID_MIDNIGHT;
import static dev.spainenergy.ingestion.testing.Fixtures.aemetBody;
import static dev.spainenergy.ingestion.testing.Fixtures.reeBody;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.application.IngestAemetDay;
import dev.spainenergy.ingestion.application.IngestReeDay;
import dev.spainenergy.ingestion.ports.AemetDataset;
import dev.spainenergy.ingestion.ports.SourceUnavailableException;
import dev.spainenergy.ingestion.testing.FakeAemetDataSource;
import dev.spainenergy.ingestion.testing.FakeReeDataSource;
import dev.spainenergy.ingestion.testing.InMemoryRawStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Story #4: the handler routes on the event's {@code source}; ports are hand-written fakes. */
class IngestionHandlerSourceTest {

    private final FakeReeDataSource ree = new FakeReeDataSource();
    private final FakeAemetDataSource aemet = new FakeAemetDataSource();
    private final InMemoryRawStore store = new InMemoryRawStore();
    private final AtomicInteger aemetBuilds = new AtomicInteger();
    private final Supplier<IngestAemetDay> aemetUseCase = () -> {
        aemetBuilds.incrementAndGet();
        return new IngestAemetDay(aemet, store, JUST_AFTER_MADRID_MIDNIGHT);
    };
    private final IngestionHandler handler =
            new IngestionHandler(new IngestReeDay(ree, store, JUST_AFTER_MADRID_MIDNIGHT), aemetUseCase);

    private static Map<String, Object> event(String source, String date) {
        Map<String, Object> event = new HashMap<>();
        if (source != null) {
            event.put("source", source);
        }
        event.put("date", date);
        return event;
    }

    // Criterion 1: AEMET event -> bytes unchanged under the AEMET key, result names source, date and keys.

    @Test
    void aemetEventWritesDatosAndReturnsSourceDateAndKeys() {
        byte[] body = aemetBody("handler");
        aemet.respondingWith(body.clone());

        Map<String, Object> result = handler.handleRequest(event("aemet", "2026-10-20"), null);

        assertEquals(Map.of("source", "aemet", "date", "2026-10-20", "keys", List.of(AEMET_KEY_2026_10_20)), result);
        assertEquals(
                List.of(new FakeAemetDataSource.Call(AemetDataset.DAILY_CLIMATOLOGY, SpanishDay.parse("2026-10-20"))),
                aemet.calls());
        assertArrayEquals(body, store.objects().get(AEMET_KEY_2026_10_20));
        assertTrue(ree.calls().isEmpty(), "REE must not be called for an AEMET event");
    }

    // Criterion 2: same event twice -> one object, overwritten.

    @Test
    void aemetEventRunTwiceOverwritesTheSameKey() {
        byte[] latest = aemetBody("latest");
        aemet.respondingWith(aemetBody("old"), latest);

        handler.handleRequest(event("aemet", "2026-10-20"), null);
        handler.handleRequest(event("aemet", "2026-10-20"), null);

        assertEquals(1, store.objects().size());
        assertArrayEquals(latest, store.objects().get(AEMET_KEY_2026_10_20));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-03-29", "2026-10-25"})
    void aemetDstDayGivesOneObjectUnderItsOwnDate(String date) {
        aemet.respondingWith(aemetBody("dst"));

        Map<String, Object> result = handler.handleRequest(event("aemet", date), null);

        String key = "bronze/aemet/daily-climatology/date=" + date + "/daily-climatology.json";
        assertEquals(date, result.get("date"));
        assertEquals(List.of(key), result.get("keys"));
        assertEquals(List.of(key), List.copyOf(store.objects().keySet()));
    }

    // Criterion 3: no date -> today in Spain minus 5; too recent fails before any call.

    @Test
    void aemetEventWithoutDateIngestsTodayInSpainMinusFiveDays() {
        aemet.respondingWith(aemetBody("default"));
        Map<String, Object> event = new HashMap<>();
        event.put("source", "aemet");

        Map<String, Object> result = handler.handleRequest(event, null);

        assertEquals("2026-11-23", result.get("date"));
        assertEquals(
                List.of("bronze/aemet/daily-climatology/date=2026-11-23/daily-climatology.json"), result.get("keys"));
    }

    @Test
    void aemetEventWithNullDateIngestsTodayInSpainMinusFiveDays() {
        // The pipeline passes {"date": null} when its input has no dates.
        aemet.respondingWith(aemetBody("pipeline-default"));

        Map<String, Object> result = handler.handleRequest(event("aemet", null), null);

        assertEquals("2026-11-23", result.get("date"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-11-24", "2026-11-27", "2026-11-28", "2026-12-01"})
    void aemetDateLessThanFiveDaysOldFailsBeforeAnyCall(String date) {
        aemet.respondingWith(aemetBody("must-not-be-used"));

        assertThrows(IllegalArgumentException.class, () -> handler.handleRequest(event("aemet", date), null), date);

        assertTrue(aemet.calls().isEmpty(), "AEMET must not be called for " + date);
        assertEquals(0, store.putCount(), "S3 must not be called for " + date);
    }

    // Criterion 4: AEMET failure fails the invocation with SourceUnavailableException (unwrapped), nothing written.

    @Test
    void aemetFailureFailsInvocationUnwrappedAndWritesNothing() {
        aemet.failingWith(new SourceUnavailableException(
                "daily-climatology 2026-10-20 estado 404: No hay datos que satisfagan esos criterios"));

        SourceUnavailableException e = assertThrows(
                SourceUnavailableException.class, () -> handler.handleRequest(event("aemet", "2026-10-20"), null));

        assertTrue(e.getMessage().contains("No hay datos que satisfagan esos criterios"), e.getMessage());
        assertEquals(0, store.putCount());
    }

    // Criterion 5: no source -> REE, unchanged; "ree" too; result adds source "ree"; unknown source fails first.

    @Test
    void eventWithoutSourceRunsReeAsBefore() {
        byte[] body = reeBody("no-source");
        ree.respondingWith(body);

        Map<String, Object> result = handler.handleRequest(event(null, "2026-11-27"), null);

        assertEquals("2026-11-27", result.get("date"));
        assertEquals(List.of(DEMAND_KEY_2026_11_27), result.get("keys"));
        assertEquals("ree", result.get("source"));
        assertArrayEquals(body, store.objects().get(DEMAND_KEY_2026_11_27));
        assertTrue(aemet.calls().isEmpty());
    }

    @Test
    void emptyScheduledEventRunsReeForYesterday() {
        ree.respondingWith(reeBody("scheduled"));

        Map<String, Object> result = handler.handleRequest(new HashMap<>(), null);

        assertEquals("ree", result.get("source"));
        assertEquals("2026-11-27", result.get("date"));
    }

    @Test
    void explicitReeSourceRunsRee() {
        ree.respondingWith(reeBody("explicit"));

        Map<String, Object> result = handler.handleRequest(event("ree", "2026-11-27"), null);

        assertEquals(Map.of("source", "ree", "date", "2026-11-27", "keys", List.of(DEMAND_KEY_2026_11_27)), result);
    }

    @Test
    void reeEventsNeverBuildTheAemetUseCase() {
        ree.respondingWith(reeBody("lazy"));

        handler.handleRequest(event(null, "2026-11-27"), null);
        handler.handleRequest(event("ree", "2026-11-27"), null);
        handler.handleRequest(new HashMap<>(), null);

        assertEquals(0, aemetBuilds.get(), "the AEMET use case (and its API key) must not be built for REE");
    }

    @Test
    void constructingTheHandlerDoesNotBuildTheAemetUseCase() {
        new IngestionHandler(new IngestReeDay(ree, store, JUST_AFTER_MADRID_MIDNIGHT), aemetUseCase);

        assertEquals(0, aemetBuilds.get());
    }

    @Test
    void aemetUseCaseFailureToBuildFailsOnlyTheAemetInvocation() {
        // Stands in for a missing AEMET_API_KEY_PARAMETER: building the AEMET side fails, REE keeps working.
        IngestionHandler withBrokenAemet =
                new IngestionHandler(new IngestReeDay(ree, store, JUST_AFTER_MADRID_MIDNIGHT), () -> {
                    throw new IllegalStateException("AEMET_API_KEY_PARAMETER is not set");
                });
        ree.respondingWith(reeBody("still-works"));

        assertThrows(RuntimeException.class, () -> withBrokenAemet.handleRequest(event("aemet", "2026-10-20"), null));
        Map<String, Object> result = withBrokenAemet.handleRequest(event(null, "2026-11-27"), null);

        assertEquals(List.of(DEMAND_KEY_2026_11_27), result.get("keys"));
        assertEquals(1, store.putCount(), "only the REE object is written");
    }

    @ParameterizedTest
    @ValueSource(strings = {"omie", "aws.scheduler", "esios", ""})
    void unknownSourceFailsBeforeAnyCall(String source) {
        ree.respondingWith(reeBody("must-not-be-used"));
        aemet.respondingWith(aemetBody("must-not-be-used"));

        assertThrows(
                IllegalArgumentException.class, () -> handler.handleRequest(event(source, "2026-10-20"), null), source);

        assertTrue(ree.calls().isEmpty(), "REE must not be called for source " + source);
        assertTrue(aemet.calls().isEmpty(), "AEMET must not be called for source " + source);
        assertEquals(0, aemetBuilds.get(), "the AEMET use case must not be built for source " + source);
        assertEquals(0, store.putCount(), "S3 must not be called for source " + source);
    }
}
