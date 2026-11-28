package dev.spainenergy.insights.adapters.in;

import static dev.spainenergy.insights.adapters.out.athena.FakeAthenaClient.row;
import static dev.spainenergy.insights.testing.Fixtures.JAN_15;
import static dev.spainenergy.insights.testing.Fixtures.JUST_AFTER_MADRID_MIDNIGHT_JAN_16;
import static dev.spainenergy.insights.testing.Fixtures.KEY_JAN_15;
import static dev.spainenergy.insights.testing.Fixtures.completeJan15;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.UserMessage;
import dev.spainenergy.insights.adapters.out.athena.AthenaGoldReader;
import dev.spainenergy.insights.adapters.out.athena.FakeAthenaClient;
import dev.spainenergy.insights.adapters.out.llm.FakeChatModel;
import dev.spainenergy.insights.adapters.out.llm.LangChain4jSummaryWriter;
import dev.spainenergy.insights.adapters.out.s3.FakeS3Client;
import dev.spainenergy.insights.adapters.out.s3.S3SummaryStore;
import dev.spainenergy.insights.application.DailyFacts;
import dev.spainenergy.insights.application.SummarizeDay;
import dev.spainenergy.insights.application.SummaryPrompt;
import dev.spainenergy.insights.ports.HourlyDemand;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.athena.model.Row;

/** Handler + all real adapters over hand-written fake clients (Athena, ChatModel, S3). No network. */
class InsightsHandlerWiringTest {

    private static final String BUCKET = "test-lake-bucket";
    private static final String MODEL_ID = "eu.anthropic.test-model";

    private final FakeAthenaClient athena = new FakeAthenaClient();
    private final FakeChatModel model = new FakeChatModel().replyingWith("Winter demand was steady.");
    private final FakeS3Client s3 = new FakeS3Client();
    private final InsightsHandler handler = new InsightsHandler(new SummarizeDay(
            new AthenaGoldReader(athena, "primary", null, java.time.Duration.ZERO, 10),
            new LangChain4jSummaryWriter(model, MODEL_ID),
            new S3SummaryStore(s3, BUCKET),
            JUST_AFTER_MADRID_MIDNIGHT_JAN_16));

    @Test
    void goldRowsBecomeOneSummaryJsonInTheLakeBucket() throws IOException {
        athena.withPages(jan15Rows());

        Map<String, Object> result = handler.handleRequest(Map.of("date", "2025-01-15"), null);

        assertEquals(KEY_JAN_15, result.get("key"));
        assertEquals(1, s3.objects().size());
        JsonNode json = new ObjectMapper().readTree(s3.objects().get(BUCKET + "/" + KEY_JAN_15));
        assertEquals("Winter demand was steady.", json.get("summary").asText());
        assertEquals(MODEL_ID, json.get("model_id").asText());
        assertEquals(SummaryPrompt.VERSION, json.get("prompt_version").asText());
        assertEquals(20000, json.get("facts").get("avg_real_demand_mw").asDouble(), 1e-9);

        UserMessage sent = (UserMessage) model.requests().get(0).messages().get(1);
        assertEquals(SummaryPrompt.build(DailyFacts.from(completeJan15())), sent.singleText());
    }

    @Test
    void incompleteGoldDayNeitherCallsTheModelNorWritesToS3() {
        List<Row> rows = new ArrayList<>(jan15Rows());
        rows.remove(0); // drop one real hour
        athena.withPages(rows);

        assertThrows(RuntimeException.class, () -> handler.handleRequest(Map.of("date", "2025-01-15"), null));

        assertTrue(model.requests().isEmpty());
        assertTrue(s3.putRequests().isEmpty());
    }

    @Test
    void modelFailureWritesNothingToS3() {
        athena.withPages(jan15Rows());
        model.failingWith(new RuntimeException("ThrottlingException"));

        assertThrows(RuntimeException.class, () -> handler.handleRequest(Map.of("date", "2025-01-15"), null));

        assertTrue(s3.putRequests().isEmpty());
    }

    private static List<Row> jan15Rows() {
        List<Row> rows = new ArrayList<>();
        for (HourlyDemand h : completeJan15().real()) {
            rows.add(row(
                    h.hourStartUtc().toString(),
                    "real",
                    String.valueOf(h.demand().value()),
                    String.valueOf(h.minDemand().value()),
                    String.valueOf(h.maxDemand().value()),
                    String.valueOf(h.intervalCount())));
        }
        for (HourlyDemand h : completeJan15().forecasted()) {
            rows.add(row(
                    h.hourStartUtc().toString(),
                    "forecasted",
                    String.valueOf(h.demand().value()),
                    String.valueOf(h.minDemand().value()),
                    String.valueOf(h.maxDemand().value()),
                    String.valueOf(h.intervalCount())));
        }
        assertEquals(JAN_15, completeJan15().day());
        return rows;
    }
}
