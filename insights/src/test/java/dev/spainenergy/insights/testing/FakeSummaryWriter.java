package dev.spainenergy.insights.testing;

import dev.spainenergy.insights.ports.GeneratedSummary;
import dev.spainenergy.insights.ports.SummaryWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** Hand-written fake for the LLM port: records every prompt, returns queued texts (last one repeats) or fails. */
public final class FakeSummaryWriter implements SummaryWriter {

    public static final String MODEL_ID = "fake-model-v0";

    private final Deque<String> texts = new ArrayDeque<>();
    private final List<String> prompts = new ArrayList<>();
    private final List<String> systems = new ArrayList<>();
    private RuntimeException failure;
    /** Null is a valid reply here (a model answering with no text); ArrayDeque cannot hold it. */
    private boolean replyNull;

    public FakeSummaryWriter replyingWith(String... replies) {
        texts.clear();
        texts.addAll(List.of(replies));
        replyNull = false;
        failure = null;
        return this;
    }

    public FakeSummaryWriter replyingWithNullText() {
        texts.clear();
        replyNull = true;
        failure = null;
        return this;
    }

    public FakeSummaryWriter failingWith(RuntimeException exception) {
        failure = exception;
        return this;
    }

    @Override
    public GeneratedSummary write(String system, String user) {
        systems.add(system);
        prompts.add(user);
        if (failure != null) {
            throw failure;
        }
        if (replyNull) {
            return new GeneratedSummary(null, MODEL_ID);
        }
        String text = texts.size() > 1 ? texts.poll() : texts.peek();
        if (text == null) {
            throw new IllegalStateException("FakeSummaryWriter has no reply configured");
        }
        return new GeneratedSummary(text, MODEL_ID);
    }

    /** System messages received, one per call. */
    public List<String> systems() {
        return List.copyOf(systems);
    }

    /** User messages (the facts) received, one per call. */
    public List<String> prompts() {
        return List.copyOf(prompts);
    }
}
