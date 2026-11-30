package dev.spainenergy.ingestion.application;

import dev.spainenergy.domain.SpanishDay;
import java.util.Objects;

/** Builds the bronze object key. Same source, dataset and day always give the same key, so re-runs overwrite. */
public final class BronzeKey {

    private BronzeKey() {}

    public static String of(String source, String slug, SpanishDay day) {
        Objects.requireNonNull(day, "day");
        return "bronze/%s/%s/date=%s/%s.json"
                .formatted(requireName(source, "source"), requireName(slug, "slug"), day.date(), slug);
    }

    private static String requireName(String value, String what) {
        if (value == null || value.isBlank() || value.contains("/")) {
            throw new IllegalArgumentException(what + " must be a non-blank name without '/': " + value);
        }
        return value;
    }
}
