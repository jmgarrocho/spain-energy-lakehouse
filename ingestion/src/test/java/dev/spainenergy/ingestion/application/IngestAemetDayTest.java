package dev.spainenergy.ingestion.application;

import static dev.spainenergy.ingestion.testing.Fixtures.AEMET_KEY_2026_10_20;
import static dev.spainenergy.ingestion.testing.Fixtures.JUST_AFTER_MADRID_MIDNIGHT;
import static dev.spainenergy.ingestion.testing.Fixtures.aemetBody;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.ports.AemetDataset;
import dev.spainenergy.ingestion.ports.SourceUnavailableException;
import dev.spainenergy.ingestion.testing.FakeAemetDataSource;
import dev.spainenergy.ingestion.testing.FakeAemetDataSource.Call;
import dev.spainenergy.ingestion.testing.InMemoryRawStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Story #4 (AEMET ingestion), use case level. The clock is {@code JUST_AFTER_MADRID_MIDNIGHT}: today in Spain is
 * 2026-11-28 (UTC is still 2026-11-27), so the default day is 2026-11-23 and the newest accepted date too.
 */
class IngestAemetDayTest {

    private final FakeAemetDataSource source = new FakeAemetDataSource();
    private final InMemoryRawStore store = new InMemoryRawStore();
    private final IngestAemetDay useCase = new IngestAemetDay(source, store, JUST_AFTER_MADRID_MIDNIGHT);

    private static String key(String date) {
        return "bronze/aemet/daily-climatology/date=" + date + "/daily-climatology.json";
    }

    // Criterion 1: explicit date -> fetch daily climatology for that day, write bytes unchanged, return the key.

    @Test
    void ingestsExplicitDateIntoAemetBronzeKey() {
        byte[] body = aemetBody("v1");
        source.respondingWith(body.clone());

        IngestionResult result = useCase.ingest(Optional.of("2026-10-20"));

        assertEquals("aemet", result.source());
        assertEquals(SpanishDay.parse("2026-10-20"), result.day());
        assertEquals(List.of(AEMET_KEY_2026_10_20), result.keys());
        assertEquals(List.of(new Call(AemetDataset.DAILY_CLIMATOLOGY, SpanishDay.parse("2026-10-20"))), source.calls());
        assertEquals(1, store.objects().size());
        assertArrayEquals(body, store.objects().get(AEMET_KEY_2026_10_20));
    }

    @Test
    void writesAemetBytesUnchanged() {
        // Latin-1 encoded body: any decode/re-encode would change the bytes.
        byte[] body = aemetBody("latin-1 ñ");
        source.respondingWith(body.clone());

        useCase.ingest(Optional.of("2026-10-20"));

        assertArrayEquals(body, store.objects().get(AEMET_KEY_2026_10_20));
    }

    // Criterion 2: re-runs overwrite; DST days give one object under their own date.

    @Test
    void reRunOverwritesSameKeyNeverDuplicates() {
        byte[] first = aemetBody("first");
        byte[] second = aemetBody("second");
        source.respondingWith(first, second);

        List<String> firstKeys = useCase.ingest(Optional.of("2026-10-20")).keys();
        List<String> secondKeys = useCase.ingest(Optional.of("2026-10-20")).keys();

        assertEquals(firstKeys, secondKeys);
        assertEquals(1, store.objects().size());
        assertArrayEquals(second, store.objects().get(AEMET_KEY_2026_10_20));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-03-29", "2026-10-25"})
    void dstDayGivesExactlyOneObjectUnderItsOwnDate(String date) {
        source.respondingWith(aemetBody("dst"));

        List<String> keys = useCase.ingest(Optional.of(date)).keys();

        assertEquals(List.of(key(date)), keys);
        assertEquals(List.of(new Call(AemetDataset.DAILY_CLIMATOLOGY, SpanishDay.parse(date))), source.calls());
        assertEquals(1, store.putCount());
        assertEquals(List.of(key(date)), List.copyOf(store.objects().keySet()));
    }

    @Test
    void explicitDateAndDefaultDayShareTheSameKey() {
        source.respondingWith(aemetBody("a"), aemetBody("b"));

        useCase.ingest(Optional.of("2026-11-23"));
        useCase.ingest(Optional.empty());

        assertEquals(1, store.objects().size());
    }

    // Criterion 3: no date -> today in Spain minus 5 days; dates less than 5 days old fail before any call.

    @Test
    void publicationDelayIsFiveDays() {
        assertEquals(5, IngestAemetDay.PUBLICATION_DELAY_DAYS);
    }

    @Test
    void ingestsTodayInSpainMinusFiveDaysWhenNoDateGiven() {
        // Spain is 2026-11-28 while UTC is 2026-11-27: the default must follow Spain, giving 2026-11-23.
        source.respondingWith(aemetBody("default"));

        IngestionResult result = useCase.ingest(Optional.empty());

        assertEquals(SpanishDay.parse("2026-11-23"), result.day());
        assertEquals(List.of(key("2026-11-23")), result.keys());
        assertEquals(SpanishDay.parse("2026-11-23"), source.calls().get(0).day());
    }

    @Test
    void defaultDayCanBeTheShortDstDay() {
        // 2026-04-03T00:30+02:00 in Spain, still 2026-04-02 in UTC -> 2026-03-29 (23 hours).
        Clock clock = Clock.fixed(Instant.parse("2026-04-02T22:30:00Z"), ZoneOffset.UTC);
        source.respondingWith(aemetBody("short"));

        List<String> keys = new IngestAemetDay(source, store, clock)
                .ingest(Optional.empty())
                .keys();

        assertEquals(List.of(key("2026-03-29")), keys);
        assertEquals(1, store.putCount());
    }

    @Test
    void defaultDayCanBeTheLongDstDay() {
        // 2026-10-30T00:30+01:00 in Spain, still 2026-10-29 in UTC -> 2026-10-25 (25 hours).
        Clock clock = Clock.fixed(Instant.parse("2026-10-29T23:30:00Z"), ZoneOffset.UTC);
        source.respondingWith(aemetBody("long"));

        List<String> keys = new IngestAemetDay(source, store, clock)
                .ingest(Optional.empty())
                .keys();

        assertEquals(List.of(key("2026-10-25")), keys);
        assertEquals(1, store.putCount());
    }

    @Test
    void acceptsDateExactlyFiveDaysOldInSpain() {
        // With UTC's date (2026-11-27) this would be only 4 days old; Spain's date must be used.
        source.respondingWith(aemetBody("edge"));

        assertEquals(
                List.of(key("2026-11-23")),
                useCase.ingest(Optional.of("2026-11-23")).keys());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-11-24", "2026-11-25", "2026-11-26", "2026-11-27"})
    void rejectsDateLessThanFiveDaysOldWithoutCallingPorts(String date) {
        assertRejectedWithoutSideEffects(date);
    }

    @Test
    void rejectsTodayInSpainWithoutCallingPorts() {
        assertRejectedWithoutSideEffects("2026-11-28");
    }

    @Test
    void rejectsFutureDateWithoutCallingPorts() {
        assertRejectedWithoutSideEffects("2026-11-29");
        assertRejectedWithoutSideEffects("2027-01-01");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "2026/10/20", "20-10-2026", "2026-10-20T00:00:00UTC", "2026-02-30", "+2026-10-20"})
    void rejectsMalformedDateWithoutCallingPorts(String raw) {
        assertRejectedWithoutSideEffects(raw);
    }

    // Criterion 4: source failure -> SourceUnavailableException propagates, nothing written.

    @Test
    void sourceFailurePropagatesAndWritesNothing() {
        SourceUnavailableException failure =
                new SourceUnavailableException("daily-climatology 2026-10-20 estado 404 No hay datos");
        source.failingWith(failure);

        SourceUnavailableException thrown =
                assertThrows(SourceUnavailableException.class, () -> useCase.ingest(Optional.of("2026-10-20")));

        assertSame(failure, thrown);
        assertEquals(0, store.putCount());
    }

    @Test
    void failedReRunKeepsPreviousObject() {
        byte[] good = aemetBody("good");
        source.respondingWith(good);
        useCase.ingest(Optional.of("2026-10-20"));

        source.failingWith(new SourceUnavailableException("daily-climatology 2026-10-20 estado 429"));
        assertThrows(SourceUnavailableException.class, () -> useCase.ingest(Optional.of("2026-10-20")));

        assertEquals(1, store.putCount());
        assertArrayEquals(good, store.objects().get(AEMET_KEY_2026_10_20));
    }

    private void assertRejectedWithoutSideEffects(String raw) {
        source.respondingWith(aemetBody("must-not-be-used"));
        assertThrows(IllegalArgumentException.class, () -> useCase.ingest(Optional.of(raw)), raw);
        assertTrue(source.calls().isEmpty(), "AEMET must not be called for " + raw);
        assertEquals(0, store.putCount(), "S3 must not be called for " + raw);
    }
}
