package dev.spainenergy.insights.adapters.in;

import static dev.spainenergy.insights.testing.Fixtures.JUST_AFTER_MADRID_MIDNIGHT_JAN_16;
import static dev.spainenergy.insights.testing.Fixtures.KEY_JAN_15;
import static dev.spainenergy.insights.testing.Fixtures.completeJan15;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.spainenergy.insights.adapters.out.llm.FakeChatModel;
import dev.spainenergy.insights.adapters.out.llm.LangChain4jSummaryWriter;
import dev.spainenergy.insights.adapters.out.s3.FakeS3Client;
import dev.spainenergy.insights.adapters.out.s3.S3SummaryStore;
import dev.spainenergy.insights.adapters.out.trino.FakeJdbc;
import dev.spainenergy.insights.adapters.out.trino.TrinoGoldReader;
import dev.spainenergy.insights.application.SummarizeDay;
import dev.spainenergy.insights.ports.HourlyDemand;
import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Story #42, criteria 2 and 3 end to end: the local wiring (Trino gold reader + a chat model named after
 * {@code OLLAMA_MODEL_NAME}) over hand-written fakes (JDBC, ChatModel, S3). No Trino, no Ollama, no network.
 */
class InsightsHandlerLocalWiringTest {

    private static final String BUCKET = "test-lake-bucket";
    private static final String OLLAMA_MODEL = "llama3.2:3b";

    private final FakeJdbc jdbc = new FakeJdbc();
    private final FakeChatModel model = new FakeChatModel().replyingWith("Winter demand was steady.");
    private final FakeS3Client s3 = new FakeS3Client();

    private InsightsHandler localHandler() {
        Map<String, String> env = Map.of(
                "BUCKET_NAME",
                BUCKET,
                "OLLAMA_BASE_URL",
                "http://127.0.0.1:11434",
                "OLLAMA_MODEL_NAME",
                OLLAMA_MODEL,
                "TRINO_JDBC_URL",
                "jdbc:trino://127.0.0.1:8080/iceberg/gold");
        var wiring = InsightsHandler.wiring(env::get);
        assertEquals(InsightsHandler.Gold.TRINO, wiring.gold());
        assertEquals(InsightsHandler.Llm.OLLAMA, wiring.llm());
        return new InsightsHandler(new SummarizeDay(
                new TrinoGoldReader(jdbc::connection),
                new LangChain4jSummaryWriter(model, wiring.modelId()),
                new S3SummaryStore(s3, BUCKET),
                JUST_AFTER_MADRID_MIDNIGHT_JAN_16));
    }

    private void withJan15Rows() {
        for (HourlyDemand h : completeJan15().real()) {
            jdbc.withRow(row(h, "real"));
        }
        for (HourlyDemand h : completeJan15().forecasted()) {
            jdbc.withRow(row(h, "forecasted"));
        }
    }

    private static String[] row(HourlyDemand h, String series) {
        return new String[] {
            h.hourStartUtc().toString(),
            series,
            String.valueOf(h.demand().value()),
            String.valueOf(h.minDemand().value()),
            String.valueOf(h.maxDemand().value()),
            String.valueOf(h.intervalCount())
        };
    }

    @Test
    void trinoRowsBecomeOneSummaryWhoseModelIdIsTheOllamaModelName() throws IOException {
        withJan15Rows();

        Map<String, Object> result = localHandler().handleRequest(Map.of("date", "2025-01-15"), null);

        assertEquals(KEY_JAN_15, result.get("key"));
        JsonNode json = new ObjectMapper().readTree(s3.objects().get(BUCKET + "/" + KEY_JAN_15));
        assertEquals(OLLAMA_MODEL, json.get("model_id").asText());
        assertEquals("Winter demand was steady.", json.get("summary").asText());
        assertEquals(20000, json.get("facts").get("avg_real_demand_mw").asDouble(), 1e-9);
        assertTrue(jdbc.connectionClosed());
    }

    @Test
    void nullCellFromTrinoNeitherCallsTheModelNorWritesToS3() {
        withJan15Rows();
        jdbc.withRow("2025-01-15T22:00:00.000Z", "real", null, "1.0", "1.0", "12");

        assertThrows(RuntimeException.class, () -> localHandler().handleRequest(Map.of("date", "2025-01-15"), null));

        assertTrue(model.requests().isEmpty());
        assertTrue(s3.putRequests().isEmpty());
    }
}
