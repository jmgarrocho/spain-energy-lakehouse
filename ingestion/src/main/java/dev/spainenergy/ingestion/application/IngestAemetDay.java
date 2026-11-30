package dev.spainenergy.ingestion.application;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.ports.AemetDataSource;
import dev.spainenergy.ingestion.ports.AemetDataset;
import dev.spainenergy.ingestion.ports.RawResponse;
import dev.spainenergy.ingestion.ports.RawStore;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Use case: copy one day of every AEMET dataset into bronze. */
public final class IngestAemetDay {

    public static final String SOURCE = "aemet";

    /**
     * AEMET publishes daily climatologies "aproximadamente 4 días" late (OpenData FAQ v1.4, question 4.2), so
     * only days at least this many days before today in Spain are ingested; one day of margin.
     */
    public static final int PUBLICATION_DELAY_DAYS = 5;

    private final AemetDataSource source;
    private final RawStore store;
    private final Clock clock;

    public IngestAemetDay(AemetDataSource source, RawStore store, Clock clock) {
        this.source = Objects.requireNonNull(source, "source");
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Ingests the given day, or today in Spain minus {@link #PUBLICATION_DELAY_DAYS} when empty. The date is
     * validated before any call to AEMET or S3.
     *
     * @throws IllegalArgumentException if the date is malformed or less than {@link #PUBLICATION_DELAY_DAYS} old
     * @throws dev.spainenergy.ingestion.ports.SourceUnavailableException if AEMET does not return usable data
     */
    public IngestionResult ingest(Optional<String> date) {
        SpanishDay day = resolveDay(date);
        return new IngestionResult(SOURCE, day, ingest(day));
    }

    private SpanishDay resolveDay(Optional<String> date) {
        LocalDate latest = LocalDate.now(clock.withZone(SpanishDay.ZONE)).minusDays(PUBLICATION_DELAY_DAYS);
        SpanishDay day = date.map(SpanishDay::parse).orElseGet(() -> SpanishDay.of(latest));
        if (day.date().isAfter(latest)) {
            throw new IllegalArgumentException("Date " + day + " is too recent for AEMET daily climatologies"
                    + " (published about 4 days late); the latest day ingested is " + latest);
        }
        return day;
    }

    private List<String> ingest(SpanishDay day) {
        List<String> keys = new ArrayList<>();
        for (AemetDataset dataset : AemetDataset.values()) {
            RawResponse response = source.fetch(dataset, day);
            String key = BronzeKey.of(SOURCE, dataset.slug(), day);
            store.put(key, response.body());
            keys.add(key);
        }
        return keys;
    }
}
