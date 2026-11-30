package dev.spainenergy.ingestion.ports;

import dev.spainenergy.domain.SpanishDay;

/** Downloads one day of one AEMET dataset. */
public interface AemetDataSource {

    /**
     * Returns the full data file (the second step of AEMET's two-step download), unchanged.
     *
     * @throws SourceUnavailableException on non-2xx status, an {@code estado} other than 200, no data URL, an
     *     empty body, a body that is not a JSON array, or a timeout
     */
    RawResponse fetch(AemetDataset dataset, SpanishDay day);
}
