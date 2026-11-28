package dev.spainenergy.domain;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A calendar day in peninsular Spain (Europe/Madrid). REE publishes data by local day, so this is the unit
 * of ingestion. It knows its UTC bounds, which makes the 23-hour (March) and 25-hour (October) DST days
 * explicit instead of assuming 24 hours.
 */
public record SpanishDay(LocalDate date) implements Comparable<SpanishDay> {

    public static final ZoneId ZONE = ZoneId.of("Europe/Madrid");

    private static final Pattern STRICT_ISO_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    public SpanishDay {
        Objects.requireNonNull(date, "date");
    }

    public static SpanishDay of(LocalDate date) {
        return new SpanishDay(date);
    }

    /**
     * Parses a date written exactly as {@code YYYY-MM-DD}. Stricter than {@link LocalDate#parse}, which also
     * accepts signed and 5+ digit years such as {@code -0001-01-01} or {@code +10000-01-01}.
     */
    public static SpanishDay parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("Date is required, expected YYYY-MM-DD");
        }
        if (!STRICT_ISO_DATE.matcher(text).matches()) {
            throw new IllegalArgumentException("Invalid date '" + text + "', expected YYYY-MM-DD");
        }
        try {
            return new SpanishDay(LocalDate.parse(text));
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid date '" + text + "', expected YYYY-MM-DD", e);
        }
    }

    /** Yesterday as seen from Spain, whatever the UTC date is. */
    public static SpanishDay yesterday(Clock clock) {
        return new SpanishDay(LocalDate.now(clock.withZone(ZONE)).minusDays(1));
    }

    /** First instant of the day (local midnight), in UTC. */
    public Instant startUtc() {
        return date.atStartOfDay(ZONE).toInstant();
    }

    /** First instant of the next day (exclusive end), in UTC. */
    public Instant endUtc() {
        return date.plusDays(1).atStartOfDay(ZONE).toInstant();
    }

    /** Number of hours in the day: 23, 24 or 25. */
    public int hours() {
        return (int) Duration.between(startUtc(), endUtc()).toHours();
    }

    /** True if the day is complete in Spain, i.e. strictly before today in Europe/Madrid. */
    public boolean isBeforeToday(Clock clock) {
        return date.isBefore(LocalDate.now(clock.withZone(ZONE)));
    }

    @Override
    public int compareTo(SpanishDay other) {
        return date.compareTo(other.date);
    }

    @Override
    public String toString() {
        return date.toString();
    }
}
