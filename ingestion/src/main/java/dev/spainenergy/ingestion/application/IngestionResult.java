package dev.spainenergy.ingestion.application;

import dev.spainenergy.domain.SpanishDay;
import java.util.List;
import java.util.Objects;

/** What one ingestion wrote: the source ({@code ree}, {@code aemet}), the day and the bronze keys. */
public record IngestionResult(String source, SpanishDay day, List<String> keys) {

    public IngestionResult {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(day, "day");
        keys = List.copyOf(keys);
    }
}
