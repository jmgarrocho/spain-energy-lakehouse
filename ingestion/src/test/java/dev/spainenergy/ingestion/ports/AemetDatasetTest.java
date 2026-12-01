package dev.spainenergy.ingestion.ports;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class AemetDatasetTest {

    @Test
    void dailyClimatologyMapsToAemetPathAndSlug() {
        assertEquals("valores/climatologicos/diarios/datos", AemetDataset.DAILY_CLIMATOLOGY.path());
        assertEquals("daily-climatology", AemetDataset.DAILY_CLIMATOLOGY.slug());
    }
}
