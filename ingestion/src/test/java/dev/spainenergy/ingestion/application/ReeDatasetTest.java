package dev.spainenergy.ingestion.application;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ReeDatasetTest {

    @Test
    void demandRealTimeMapsToReePathAndSlug() {
        assertEquals("demanda/demanda-tiempo-real", ReeDataset.DEMAND_REAL_TIME.path());
        assertEquals("demand-real-time", ReeDataset.DEMAND_REAL_TIME.slug());
    }
}
