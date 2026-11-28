package dev.spainenergy.ingestion.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.ports.ReeDataset;
import org.junit.jupiter.api.Test;

class BronzeKeyTest {

    @Test
    void buildsBronzeKeyForDemandRealTime() {
        assertEquals(
                "bronze/ree/demand-real-time/date=2026-11-27/demand-real-time.json",
                BronzeKey.of(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27")));
    }

    @Test
    void sameDateGivesSameKey() {
        assertEquals(
                BronzeKey.of(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27")),
                BronzeKey.of(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27")));
    }

    @Test
    void differentDatesGiveDifferentKeys() {
        assertNotEquals(
                BronzeKey.of(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-26")),
                BronzeKey.of(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27")));
    }

    @Test
    void dstDaysUseTheLocalDateInTheKey() {
        assertEquals(
                "bronze/ree/demand-real-time/date=2026-03-29/demand-real-time.json",
                BronzeKey.of(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-03-29")));
        assertEquals(
                "bronze/ree/demand-real-time/date=2026-10-25/demand-real-time.json",
                BronzeKey.of(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-10-25")));
    }
}
