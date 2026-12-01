package dev.spainenergy.ingestion.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.ports.AemetDataset;
import dev.spainenergy.ingestion.ports.ReeDataset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BronzeKeyTest {

    private static String ree(String date) {
        return BronzeKey.of("ree", ReeDataset.DEMAND_REAL_TIME.slug(), SpanishDay.parse(date));
    }

    private static String aemet(String date) {
        return BronzeKey.of("aemet", AemetDataset.DAILY_CLIMATOLOGY.slug(), SpanishDay.parse(date));
    }

    @Test
    void buildsBronzeKeyForDemandRealTime() {
        assertEquals("bronze/ree/demand-real-time/date=2026-11-27/demand-real-time.json", ree("2026-11-27"));
    }

    @Test
    void sameDateGivesSameKey() {
        assertEquals(ree("2026-11-27"), ree("2026-11-27"));
    }

    @Test
    void differentDatesGiveDifferentKeys() {
        assertNotEquals(ree("2026-11-26"), ree("2026-11-27"));
    }

    @Test
    void dstDaysUseTheLocalDateInTheKey() {
        assertEquals("bronze/ree/demand-real-time/date=2026-03-29/demand-real-time.json", ree("2026-03-29"));
        assertEquals("bronze/ree/demand-real-time/date=2026-10-25/demand-real-time.json", ree("2026-10-25"));
    }

    // Story #4, criterion 1: AEMET key layout.

    @Test
    void buildsBronzeKeyForAemetDailyClimatology() {
        assertEquals("bronze/aemet/daily-climatology/date=2026-10-20/daily-climatology.json", aemet("2026-10-20"));
    }

    // Story #4, criterion 2: one key per date, DST days under their own date.

    @ParameterizedTest
    @ValueSource(strings = {"2026-03-29", "2026-10-25"})
    void aemetDstDaysUseTheirOwnDateInTheKey(String date) {
        assertEquals("bronze/aemet/daily-climatology/date=" + date + "/daily-climatology.json", aemet(date));
    }

    @Test
    void sourcesDoNotShareKeysForTheSameDate() {
        assertNotEquals(ree("2026-10-20"), aemet("2026-10-20"));
    }
}
