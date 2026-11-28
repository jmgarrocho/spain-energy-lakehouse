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

    private final ReeDataSource source;
    private final RawStore store;
    private final Clock clock;

    public IngestReeDay(ReeDataSource source, RawStore store, Clock clock) {
        this.source = Objects.requireNonNull(source, "source");
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Ingests the given day, or yesterday in Spain when empty.
     *
     * @return the bronze keys written
     * @throws IllegalArgumentException if the date is malformed, today or in the future
     */
    public List<String> ingest(Optional<String> date) {
        return ingest(resolveDay(date));
    }

    /**
     * The day to ingest: the given ISO date, or yesterday in Spain when empty.
     *
     * @throws IllegalArgumentException if the date is malformed, today or in the future
     */
    public SpanishDay resolveDay(Optional<String> date) {
        SpanishDay day = date.map(SpanishDay::parse).orElseGet(() -> SpanishDay.yesterday(clock));
        if (!day.isBeforeToday(clock)) {
            throw new IllegalArgumentException(
                    "Date " + day + " is not complete yet in Spain; only days before today can be ingested");
        }
        return day;
    }

    /** Ingests a validated day; see {@link #resolveDay}. */
    public List<String> ingest(SpanishDay day) {
        List<String> keys = new ArrayList<>();
        for (ReeDataset dataset : ReeDataset.values()) {
            // The whole body is in memory before writing: a failed fetch never leaves a partial object.
            RawResponse response = source.fetch(dataset, day);
            String key = BronzeKey.of(dataset, day);
            store.put(key, response.body());
            keys.add(key);
        }
        return List.copyOf(keys);
    }
}
