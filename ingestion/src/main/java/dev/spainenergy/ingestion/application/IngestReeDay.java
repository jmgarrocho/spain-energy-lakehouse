package dev.spainenergy.ingestion.application;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.ports.RawResponse;
import dev.spainenergy.ingestion.ports.RawStore;
import dev.spainenergy.ingestion.ports.ReeDataSource;
import dev.spainenergy.ingestion.ports.ReeDataset;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Use case: copy one complete Spanish day of every REE dataset into bronze. */
public final class IngestReeDay {

    public static final String SOURCE = "ree";

    private final ReeDataSource source;
    private final RawStore store;
    private final Clock clock;

    public IngestReeDay(ReeDataSource source, RawStore store, Clock clock) {
        this.source = Objects.requireNonNull(source, "source");
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Ingests the given day, or yesterday in Spain when empty. The only entry point, so the date is always
     * validated before any call to REE or S3.
     *
     * @throws IllegalArgumentException if the date is malformed, today or in the future
     * @throws dev.spainenergy.ingestion.ports.SourceUnavailableException if REE does not return usable data
     */
    public IngestionResult ingest(Optional<String> date) {
        SpanishDay day = resolveDay(date);
        return new IngestionResult(SOURCE, day, ingest(day));
    }

    private SpanishDay resolveDay(Optional<String> date) {
        SpanishDay day = date.map(SpanishDay::parse).orElseGet(() -> SpanishDay.yesterday(clock));
        if (!day.isBeforeToday(clock)) {
            throw new IllegalArgumentException(
                    "Date " + day + " is not complete yet in Spain; only days before today can be ingested");
        }
        return day;
    }

    private List<String> ingest(SpanishDay day) {
        List<String> keys = new ArrayList<>();
        for (ReeDataset dataset : ReeDataset.values()) {
            // The whole body is in memory before writing: a failed fetch never leaves a partial object.
            RawResponse response = source.fetch(dataset, day);
            String key = BronzeKey.of(SOURCE, dataset.slug(), day);
            store.put(key, response.body());
            keys.add(key);
        }
        return keys;
    }
}
