package dev.spainenergy.insights.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Objects;

/**
 * A day's stored summary: the facts computed in Java, the LLM text, what produced it, and the numbers in the text
 * that are not in the facts ({@link NumberCheck}; empty when all match).
 */
public record DailySummary(
        DailyFacts facts, String text, String modelId, String promptVersion, List<String> unverifiedNumbers) {

    private static final ObjectMapper JSON = new ObjectMapper();

    public DailySummary {
        Objects.requireNonNull(facts, "facts");
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(promptVersion, "promptVersion");
        unverifiedNumbers = List.copyOf(unverifiedNumbers);
    }

    /** UTF-8 JSON, snake_case like the lake tables. Instants are ISO-8601 UTC. */
    public byte[] toJson() {
        ObjectNode root = JSON.createObjectNode();
        root.put("local_date", facts.day().toString());
        ObjectNode f = root.putObject("facts");
        f.put("hours_in_day", facts.hours());
        f.put("avg_real_demand_mw", facts.averageReal().value());
        extreme(f.putObject("max_real_demand"), facts.peakReal());
        extreme(f.putObject("min_real_demand"), facts.minimumReal());
        f.put("forecast_mae_mw", facts.forecastMae().value());
        f.put("forecast_wape_percent", facts.forecastWapePercent());
        f.put("forecast_bias_mw", facts.forecastBiasMw());
        root.put("summary", text);
        root.put("model_id", modelId);
        root.put("prompt_version", promptVersion);
        ArrayNode unverified = root.putArray("unverified_numbers");
        unverifiedNumbers.forEach(unverified::add);
        try {
            return JSON.writeValueAsBytes(root);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void extreme(ObjectNode node, DailyFacts.Extreme extreme) {
        node.put("hour_start_utc", extreme.hourStartUtc().toString());
        node.put("local_time", extreme.localTime());
        node.put("demand_mw", extreme.demand().value());
    }
}
