package dev.spainenergy.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SpanishDayTest {

    /** Clocks are deliberately in UTC: the domain must apply Europe/Madrid itself, not trust the clock zone. */
    private static Clock utcClockAt(String instant) {
        return Clock.fixed(Instant.parse(instant), ZoneOffset.UTC);
    }

    @Test
    void zoneIsEuropeMadrid() {
        assertEquals(ZoneId.of("Europe/Madrid"), SpanishDay.ZONE);
    }

    @Test
    void parsesIsoDate() {
        SpanishDay day = SpanishDay.parse("2026-11-27");
        assertEquals(LocalDate.of(2026, 11, 27), day.date());
        assertEquals(SpanishDay.of(LocalDate.of(2026, 11, 27)), day);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "2026/11/27",
                "27-11-2026",
                "2026-11-27T00:00",
                "2026-13-01",
                "2026-02-30",
                "yesterday",
                "-0001-01-01",
                "+10000-01-01",
                "+2026-11-27"
            })
    void rejectsDateNotInYyyyMmDdFormat(String raw) {
        assertThrows(IllegalArgumentException.class, () -> SpanishDay.parse(raw));
    }

    @Test
    void rejectsNullDate() {
        assertThrows(RuntimeException.class, () -> SpanishDay.parse(null));
    }

    @Test
    void regularWinterDayHas24HoursAndUtcBounds() {
        SpanishDay day = SpanishDay.parse("2026-11-27");
        assertEquals(24, day.hours());
        assertEquals(Instant.parse("2026-11-26T23:00:00Z"), day.startUtc());
        assertEquals(Instant.parse("2026-11-27T23:00:00Z"), day.endUtc());
    }

    @Test
    void regularSummerDayHas24HoursAndUtcBounds() {
        SpanishDay day = SpanishDay.parse("2026-07-15");
        assertEquals(24, day.hours());
        assertEquals(Instant.parse("2026-07-14T22:00:00Z"), day.startUtc());
        assertEquals(Instant.parse("2026-07-15T22:00:00Z"), day.endUtc());
    }

    @Test
    void springForwardDayHas23HoursAndUtcBounds() {
        SpanishDay day = SpanishDay.parse("2026-03-29");
        assertEquals(23, day.hours());
        assertEquals(Instant.parse("2026-03-28T23:00:00Z"), day.startUtc());
        assertEquals(Instant.parse("2026-03-29T22:00:00Z"), day.endUtc());
    }

    @Test
    void fallBackDayHas25HoursAndUtcBounds() {
        SpanishDay day = SpanishDay.parse("2026-10-25");
        assertEquals(25, day.hours());
        assertEquals(Instant.parse("2026-10-24T22:00:00Z"), day.startUtc());
        assertEquals(Instant.parse("2026-10-25T23:00:00Z"), day.endUtc());
    }

    @Test
    void endIsExclusiveAndEqualsStartOfNextDay() {
        for (String date : new String[] {"2026-03-28", "2026-03-29", "2026-10-24", "2026-10-25", "2026-12-31"}) {
            SpanishDay day = SpanishDay.parse(date);
            SpanishDay next = SpanishDay.of(day.date().plusDays(1));
            assertEquals(next.startUtc(), day.endUtc(), date);
        }
    }

    @Test
    void yesterdayUsesMadridDateNotUtcDate() {
        // 2026-11-28T00:30+01:00 in Madrid, still 2026-11-27 in UTC.
        assertEquals(SpanishDay.parse("2026-11-27"), SpanishDay.yesterday(utcClockAt("2026-11-27T23:30:00Z")));
    }

    @Test
    void yesterdayJustBeforeMadridMidnight() {
        // 2026-11-27T23:59+01:00 in Madrid.
        assertEquals(SpanishDay.parse("2026-11-26"), SpanishDay.yesterday(utcClockAt("2026-11-27T22:59:00Z")));
    }

    @Test
    void yesterdayInSummerTimeUsesPlusTwoOffset() {
        // 2026-07-16T00:30+02:00 in Madrid, still 2026-07-15T22:30 in UTC.
        assertEquals(SpanishDay.parse("2026-07-15"), SpanishDay.yesterday(utcClockAt("2026-07-15T22:30:00Z")));
    }

    @Test
    void yesterdayOfDayAfterDstChangeIsTheDstDay() {
        assertEquals(SpanishDay.parse("2026-03-29"), SpanishDay.yesterday(utcClockAt("2026-03-30T05:00:00Z")));
        assertEquals(SpanishDay.parse("2026-10-25"), SpanishDay.yesterday(utcClockAt("2026-10-26T05:00:00Z")));
    }

    @Test
    void isBeforeTodayComparesAgainstMadridToday() {
        // Madrid today is 2026-11-28 although UTC is still 2026-11-27.
        Clock clock = utcClockAt("2026-11-27T23:30:00Z");
        assertTrue(SpanishDay.parse("2026-11-27").isBeforeToday(clock));
        assertTrue(SpanishDay.parse("2020-01-01").isBeforeToday(clock));
        assertFalse(SpanishDay.parse("2026-11-28").isBeforeToday(clock));
        assertFalse(SpanishDay.parse("2026-11-29").isBeforeToday(clock));
    }

    @Test
    void yesterdayIsAlwaysBeforeToday() {
        Clock clock = utcClockAt("2026-10-25T01:30:00Z");
        assertTrue(SpanishDay.yesterday(clock).isBeforeToday(clock));
    }
}
