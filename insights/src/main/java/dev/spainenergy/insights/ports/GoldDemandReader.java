package dev.spainenergy.insights.ports;

import dev.spainenergy.domain.SpanishDay;

/** Reads one Spanish day of hourly demand from gold. A day with no rows gives empty lists, not an error. */
public interface GoldDemandReader {

    DemandSeries read(SpanishDay day);
}
