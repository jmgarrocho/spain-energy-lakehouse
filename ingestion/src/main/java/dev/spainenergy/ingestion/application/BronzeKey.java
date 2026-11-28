package dev.spainenergy.ingestion.application;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.ports.ReeDataset;

/** Builds the bronze object key. Same dataset and day always give the same key, so re-runs overwrite. */
public final class BronzeKey {

    private static final String SOURCE = "ree";

    private BronzeKey() {}

    public static String of(ReeDataset dataset, SpanishDay day) {
        return "bronze/%s/%s/date=%s/%s.json".formatted(SOURCE, dataset.slug(), day.date(), dataset.slug());
    }
}
