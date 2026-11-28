package dev.spainenergy.insights.application;

import static dev.spainenergy.insights.testing.Fixtures.JAN_15_AVERAGE_MW;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_MAE_MW;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_MIN_LOCAL;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_MIN_MW;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_PEAK_LOCAL;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_PEAK_MW;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15_WAPE_PERCENT;
import static dev.spainenergy.insights.testing.Fixtures.completeJan15;
import static dev.spainenergy.insights.testing.Fixtures.completeOctober26;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * JSON layout assumed (snake_case, like the lake):
 *
 * <pre>
 * {"local_date": "2025-01-15",
 *  "facts": {"hours_in_day": 24, "avg_real_demand_mw": 20000.0,
 *            "max_real_demand":    {"hour_start_utc": "2025-01-15T03:00:00Z", "local_time": "04:00 CET", "demand_mw": 21150.0},
 *            "min_real_demand": {"hour_start_utc": "...", "local_time": "...", "demand_mw": ...},
 *            "forecast_mae_mw": 200.0, "forecast_wape_percent": 1.0},
 *  "summary": "...", "model_id": "...", "prompt_version": "..."}
 * </pre>
 */
class DailySummaryTest {

    private static final double EPS = 1e-9;
    private static final ObjectMapper JSON = new ObjectMapper();

    // Criterion 1: summary.json holds the facts, the LLM text, the model id and the prompt version.

    @Test
    void jsonHoldsFactsTextModelIdAndPromptVersion() throws IOException {
        DailyFacts facts = DailyFacts.from(completeJan15());
        DailySummary summary =
                new DailySummary(facts, "Demand was steady.", "model-x", SummaryPrompt.VERSION, List.of());

        JsonNode json = JSON.readTree(summary.toJson());

        assertEquals("2025-01-15", json.get("local_date").asText());
        JsonNode f = json.get("facts");
        assertEquals(24, f.get("hours_in_day").asInt());
        assertEquals(JAN_15_AVERAGE_MW, f.get("avg_real_demand_mw").asDouble(), EPS);
        assertEquals(JAN_15_PEAK_MW, f.get("max_real_demand").get("demand_mw").asDouble(), EPS);
        assertEquals(
                JAN_15_PEAK_LOCAL, f.get("max_real_demand").get("local_time").asText());
        assertEquals(
                "2025-01-15T03:00:00Z",
                f.get("max_real_demand").get("hour_start_utc").asText());
        assertEquals(JAN_15_MIN_MW, f.get("min_real_demand").get("demand_mw").asDouble(), EPS);
        assertEquals(
                JAN_15_MIN_LOCAL, f.get("min_real_demand").get("local_time").asText());
        assertEquals(
                "2025-01-15T08:00:00Z",
                f.get("min_real_demand").get("hour_start_utc").asText());
        assertEquals(JAN_15_MAE_MW, f.get("forecast_mae_mw").asDouble(), EPS);
        assertEquals(JAN_15_WAPE_PERCENT, f.get("forecast_wape_percent").asDouble(), EPS);
        assertEquals(0, f.get("forecast_bias_mw").asDouble(), EPS);
        assertEquals("Demand was steady.", json.get("summary").asText());
        assertEquals("model-x", json.get("model_id").asText());
        assertEquals(SummaryPrompt.VERSION, json.get("prompt_version").asText());
    }

    @Test
    void jsonIsUtf8AndKeepsNonAsciiText() throws IOException {
        DailyFacts facts = DailyFacts.from(completeJan15());
        String text = "La demanda máxima fue a las 04:00 · energía";

        byte[] bytes = new DailySummary(facts, text, "m", "v", List.of()).toJson();

        assertEquals(
                text,
                JSON.readTree(new String(bytes, StandardCharsets.UTF_8))
                        .get("summary")
                        .asText());
    }

    // Criterion 3: the two October 02:00 hours stay distinct in the stored JSON.

    @Test
    void octoberJsonKeepsBothOffsetsAndUtcInstants() throws IOException {
        DailySummary summary = new DailySummary(DailyFacts.from(completeOctober26()), "t", "m", "v", List.of());

        JsonNode f = JSON.readTree(summary.toJson()).get("facts");

        assertEquals(25, f.get("hours_in_day").asInt());
        assertEquals("02:00 CEST", f.get("max_real_demand").get("local_time").asText());
        assertEquals(
                "2025-10-26T00:00:00Z",
                f.get("max_real_demand").get("hour_start_utc").asText());
        assertEquals("02:00 CET", f.get("min_real_demand").get("local_time").asText());
        assertEquals(
                "2025-10-26T01:00:00Z",
                f.get("min_real_demand").get("hour_start_utc").asText());
    }
}
