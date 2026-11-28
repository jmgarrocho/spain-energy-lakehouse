package dev.spainenergy.insights.ports;

import dev.spainenergy.domain.SpanishDay;
import java.util.List;
import java.util.Objects;

/** The gold rows of one Spanish day: hourly {@code real} and {@code forecasted} demand, in any order. */
public record DemandSeries(SpanishDay day, List<HourlyDemand> real, List<HourlyDemand> forecasted) {

    public DemandSeries {
        Objects.requireNonNull(day, "day");
        real = List.copyOf(real);
        forecasted = List.copyOf(forecasted);
    }
}
