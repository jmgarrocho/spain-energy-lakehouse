package dev.spainenergy.ingestion.application;

import static dev.spainenergy.ingestion.testing.Fixtures.DEMAND_KEY_2026_11_27;
import static dev.spainenergy.ingestion.testing.Fixtures.JUST_AFTER_MADRID_MIDNIGHT;
import static dev.spainenergy.ingestion.testing.Fixtures.reeBody;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.ports.ReeDataset;
import dev.spainenergy.ingestion.ports.SourceUnavailableException;
import dev.spainenergy.ingestion.testing.FakeReeDataSource;
import dev.spainenergy.ingestion.testing.FakeReeDataSource.Call;
import dev.spainenergy.ingestion.testing.InMemoryRawStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class IngestReeDayTest {

    private final FakeReeDataSource source = new FakeReeDataSource();
    private final InMemoryRawStore store = new InMemoryRawStore();
    private final IngestReeDay useCase = new IngestReeDay(source, store, JUST_AFTER_MADRID_MIDNIGHT);

    // Criterion 1: explicit date -> request REE demand dataset, write bytes unchanged to the bronze key.

    @Test
    void ingestsExplicitDateIntoBronzeKey() {
        byte[] body = reeBody("v1");
        source.respondingWith(body);

        List<String> keys = useCase.ingest(Optional.of("2026-11-27")).keys();

        assertEquals(List.of(DEMAND_KEY_2026_11_27), keys);
        assertEquals(List.of(new Call(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27"))), source.calls());
        assertEquals(1, store.objects().size());
        assertArrayEquals(body, store.objects().get(DEMAND_KEY_2026_11_27));
    }

    @Test
    void writesResponseBytesUnchanged() {
        byte[] body = reeBody("bytes-unchanged");
        source.respondingWith(body.clone());

        useCase.ingest(Optional.of("2026-11-27"));

        assertArrayEquals(body, store.objects().get(DEMAND_KEY_2026_11_27));
    }

    // Criterion 2: no date -> yesterday in Europe/Madrid.

    @Test
    void ingestsYesterdayInMadridWhenNoDateGiven() {
        source.respondingWith(reeBody("yesterday"));

        List<String> keys = useCase.ingest(Optional.empty()).keys();

        assertEquals(List.of(DEMAND_KEY_2026_11_27), keys);
        assertEquals(SpanishDay.parse("2026-11-27"), source.calls().get(0).day());
    }

    @Test
    void ingestsYesterdayInMadridDuringSummerTime() {
        // 2026-07-16T00:30+02:00 in Madrid, 2026-07-15T22:30 in UTC.
        Clock clock = Clock.fixed(Instant.parse("2026-07-15T22:30:00Z"), ZoneOffset.UTC);
        source.respondingWith(reeBody("summer"));

        List<String> keys =
                new IngestReeDay(source, store, clock).ingest(Optional.empty()).keys();

        assertEquals(List.of("bronze/ree/demand-real-time/date=2026-07-15/demand-real-time.json"), keys);
    }

    @Test
    void ingestsYesterdayWhenItWasAShortDstDay() {
        Clock clock = Clock.fixed(Instant.parse("2026-03-30T04:00:00Z"), ZoneOffset.UTC);
        source.respondingWith(reeBody("dst"));

        List<String> keys =
                new IngestReeDay(source, store, clock).ingest(Optional.empty()).keys();

        assertEquals(List.of("bronze/ree/demand-real-time/date=2026-03-29/demand-real-time.json"), keys);
        assertEquals(1, source.calls().size());
    }

    // Criterion 3: re-run overwrites, never duplicates.

    @Test
    void reRunOverwritesWithLatestResponse() {
        byte[] first = reeBody("first");
        byte[] second = reeBody("second");
        source.respondingWith(first, second);

        List<String> firstKeys = useCase.ingest(Optional.of("2026-11-27")).keys();
        List<String> secondKeys = useCase.ingest(Optional.of("2026-11-27")).keys();

        assertEquals(firstKeys, secondKeys);
        assertEquals(1, store.objects().size());
        assertArrayEquals(second, store.objects().get(DEMAND_KEY_2026_11_27));
    }

    @Test
    void explicitDateAndDefaultYesterdayShareTheSameKey() {
        source.respondingWith(reeBody("a"), reeBody("b"));

        useCase.ingest(Optional.of("2026-11-27"));
        useCase.ingest(Optional.empty());

        assertEquals(1, store.objects().size());
    }

    // Criterion 4: source failure -> exception propagates, nothing written.

    @Test
    void sourceFailurePropagatesAndWritesNothing() {
        SourceUnavailableException failure = new SourceUnavailableException("demand-real-time 2026-11-27 status 503");
        source.failingWith(failure);

        SourceUnavailableException thrown =
                assertThrows(SourceUnavailableException.class, () -> useCase.ingest(Optional.of("2026-11-27")));

        assertSame(failure, thrown);
        assertEquals(0, store.putCount());
    }

    @Test
    void failedReRunKeepsPreviousObject() {
        byte[] good = reeBody("good");
        source.respondingWith(good);
        useCase.ingest(Optional.of("2026-11-27"));

        source.failingWith(new SourceUnavailableException("demand-real-time 2026-11-27 timeout"));
        assertThrows(SourceUnavailableException.class, () -> useCase.ingest(Optional.of("2026-11-27")));

        assertEquals(1, store.putCount());
        assertArrayEquals(good, store.objects().get(DEMAND_KEY_2026_11_27));
    }

    // Criterion 5: invalid, today or future date -> validation error, no port called.

    @Test
    void rejectsTodayInMadridWithoutCallingPorts() {
        // Madrid today is 2026-11-28 even though UTC is still 2026-11-27.
        assertRejectedWithoutSideEffects("2026-11-28");
    }

    @Test
    void rejectsFutureDateWithoutCallingPorts() {
        assertRejectedWithoutSideEffects("2026-11-29");
        assertRejectedWithoutSideEffects("2027-01-01");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " ",
                "2026/11/27",
                "27-11-2026",
                "2026-11-27T00:00",
                "2026-02-30",
                "tomorrow",
                "-0001-01-01",
                "+2026-11-27"
            })
    void rejectsMalformedDateWithoutCallingPorts(String raw) {
        assertRejectedWithoutSideEffects(raw);
    }

    @Test
    void acceptsMadridYesterdayEvenThoughItIsTodayInUtc() {
        source.respondingWith(reeBody("edge"));

        List<String> keys = useCase.ingest(Optional.of("2026-11-27")).keys();

        assertTrue(keys.contains(DEMAND_KEY_2026_11_27));
    }

    // Criterion 6: DST days are ingested as one day, one object.

    @Test
    void ingestsDstDaysAsSingleObject() {
        Clock later = Clock.fixed(Instant.parse("2026-11-27T12:00:00Z"), ZoneOffset.UTC);
        IngestReeDay laterUseCase = new IngestReeDay(source, store, later);
        source.respondingWith(reeBody("dst"));

        assertEquals(
                List.of("bronze/ree/demand-real-time/date=2026-03-29/demand-real-time.json"),
                laterUseCase.ingest(Optional.of("2026-03-29")).keys());
        assertEquals(
                List.of("bronze/ree/demand-real-time/date=2026-10-25/demand-real-time.json"),
                laterUseCase.ingest(Optional.of("2026-10-25")).keys());
        assertEquals(2, store.objects().size());
        assertEquals(SpanishDay.parse("2026-03-29"), source.calls().get(0).day());
        assertEquals(SpanishDay.parse("2026-10-25"), source.calls().get(1).day());
    }

    private void assertRejectedWithoutSideEffects(String raw) {
        source.respondingWith(reeBody("must-not-be-used"));
        assertThrows(IllegalArgumentException.class, () -> useCase.ingest(Optional.of(raw)), raw);
        assertTrue(source.calls().isEmpty(), "REE must not be called for " + raw);
        assertEquals(0, store.putCount(), "S3 must not be called for " + raw);
    }
}
