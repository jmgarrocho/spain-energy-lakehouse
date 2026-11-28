package dev.spainenergy.insights.testing;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.insights.ports.DemandSeries;
import dev.spainenergy.insights.ports.GoldDemandReader;
import java.util.ArrayList;
import java.util.List;

/** Hand-written fake for the gold port: returns a configured series or throws a configured failure. */
public final class FakeGoldDemandReader implements GoldDemandReader {

    private final List<SpanishDay> calls = new ArrayList<>();
    private DemandSeries series;
    private RuntimeException failure;

    public FakeGoldDemandReader returning(DemandSeries series) {
        this.series = series;
        this.failure = null;
        return this;
    }

    public FakeGoldDemandReader failingWith(RuntimeException exception) {
        this.failure = exception;
        return this;
    }

    @Override
    public DemandSeries read(SpanishDay day) {
        calls.add(day);
        if (failure != null) {
            throw failure;
        }
        if (series == null) {
            throw new IllegalStateException("FakeGoldDemandReader has no series configured");
        }
        return series;
    }

    public List<SpanishDay> calls() {
        return List.copyOf(calls);
    }
}
