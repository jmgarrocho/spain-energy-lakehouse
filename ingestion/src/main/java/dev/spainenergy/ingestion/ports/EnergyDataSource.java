package dev.spainenergy.ingestion.ports;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.application.ReeDataset;

/** Downloads one day of one dataset. */
public interface EnergyDataSource {

    /**
     * Returns the full response body.
     *
     * @throws SourceUnavailableException on non-2xx status, empty body or timeout
     */
    RawResponse fetch(ReeDataset dataset, SpanishDay day);
}
