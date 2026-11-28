package dev.spainenergy.ingestion.testing;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.ports.RawResponse;
import dev.spainenergy.ingestion.ports.ReeDataSource;
import dev.spainenergy.ingestion.ports.ReeDataset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** Hand-written fake for the REE port: returns queued bodies (last one repeats) or throws a configured failure. */
public final class FakeReeDataSource implements ReeDataSource {

    public record Call(ReeDataset dataset, SpanishDay day) {}

    private final Deque<byte[]> bodies = new ArrayDeque<>();
    private final List<Call> calls = new ArrayList<>();
    private RuntimeException failure;

    public FakeReeDataSource respondingWith(byte[]... responses) {
        bodies.clear();
        bodies.addAll(List.of(responses));
        failure = null;
        return this;
    }

    public FakeReeDataSource failingWith(RuntimeException exception) {
        failure = exception;
        return this;
    }

    @Override
    public RawResponse fetch(ReeDataset dataset, SpanishDay day) {
        calls.add(new Call(dataset, day));
        if (failure != null) {
            throw failure;
        }
        byte[] body = bodies.size() > 1 ? bodies.poll() : bodies.peek();
        if (body == null) {
            throw new IllegalStateException("FakeReeDataSource has no response configured");
        }
        return new RawResponse(body);
    }

    public List<Call> calls() {
        return List.copyOf(calls);
    }
}
