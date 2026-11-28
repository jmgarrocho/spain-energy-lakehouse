package dev.spainenergy.insights.application;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.insights.ports.GeneratedSummary;
import dev.spainenergy.insights.ports.GoldDemandReader;
import dev.spainenergy.insights.ports.SummaryStore;
import dev.spainenergy.insights.ports.SummaryWriter;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Use case: summarise one complete Spanish day of gold demand with the LLM and store it. */
public final class SummarizeDay {

    /** The summarised day, the key written and the numbers in the text not found in the facts. */
    public record Result(SpanishDay day, String key, List<String> unverifiedNumbers) {}

    private final GoldDemandReader gold;
    private final SummaryWriter writer;
    private final SummaryStore store;
    private final Clock clock;

    public SummarizeDay(GoldDemandReader gold, SummaryWriter writer, SummaryStore store, Clock clock) {
        this.gold = Objects.requireNonNull(gold, "gold");
        this.writer = Objects.requireNonNull(writer, "writer");
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Summarises the given day, or yesterday in Spain when empty. The store is written last and only once, so a
     * failure in any step leaves the previous summary (if any) untouched.
     *
     * @throws IllegalArgumentException if the date is malformed, today or in the future
     * @throws IllegalStateException if gold does not hold the complete day or the LLM returns no text
     */
    public Result summarize(Optional<String> date) {
        SpanishDay day = resolveDay(date);
        DailyFacts facts = DailyFacts.from(gold.read(day));
        String prompt = SummaryPrompt.build(facts);
        GeneratedSummary generated = writer.write(SummaryPrompt.SYSTEM, prompt);
        if (generated.text() == null || generated.text().isBlank()) {
            throw new IllegalStateException("The LLM returned no summary text for " + day);
        }
        String text = generated.text().strip();
        // A warning, not a failure: the summary is stored with the numbers that did not match (decided in #12).
        List<String> unverified = NumberCheck.unverified(text, prompt);
        DailySummary summary = new DailySummary(facts, text, generated.modelId(), SummaryPrompt.VERSION, unverified);
        String key = SummaryKey.of(day);
        store.put(key, summary.toJson());
        return new Result(day, key, unverified);
    }

    private SpanishDay resolveDay(Optional<String> date) {
        SpanishDay day = date.map(SpanishDay::parse).orElseGet(() -> SpanishDay.yesterday(clock));
        if (!day.isBeforeToday(clock)) {
            throw new IllegalArgumentException(
                    "Date " + day + " is not complete yet in Spain; only days before today can be summarised");
        }
        return day;
    }
}
