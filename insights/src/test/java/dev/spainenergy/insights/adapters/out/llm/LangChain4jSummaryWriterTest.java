package dev.spainenergy.insights.adapters.out.llm;

import static dev.spainenergy.insights.testing.Fixtures.JUST_AFTER_MADRID_MIDNIGHT_JAN_16;
import static dev.spainenergy.insights.testing.Fixtures.KEY_JAN_15;
import static dev.spainenergy.insights.testing.Fixtures.completeJan15;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.spainenergy.insights.application.DailyFacts;
import dev.spainenergy.insights.application.SummarizeDay;
import dev.spainenergy.insights.application.SummaryPrompt;
import dev.spainenergy.insights.ports.GeneratedSummary;
import dev.spainenergy.insights.testing.FakeGoldDemandReader;
import dev.spainenergy.insights.testing.InMemorySummaryStore;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class LangChain4jSummaryWriterTest {

    private static final String MODEL_ID = "eu.anthropic.test-model";

    private final FakeChatModel model = new FakeChatModel();
    private final LangChain4jSummaryWriter writer = new LangChain4jSummaryWriter(model, MODEL_ID);

    // Criterion 1: the LLM text and the model id are returned.

    @Test
    void returnsModelTextAndConfiguredModelId() {
        model.replyingWith("Demand peaked early.");

        GeneratedSummary summary = writer.write("the rules", "the facts");

        assertEquals("Demand peaked early.", summary.text());
        assertEquals(MODEL_ID, summary.modelId());
    }

    // Criterion 2: the model receives the prompt and nothing else; no network (fake ChatModel).

    @Test
    void sendsTheInstructionsAsSystemMessageAndTheFactsAsTheOnlyUserMessage() {
        writer.write("the rules", "only these facts");

        assertEquals(1, model.requests().size());
        List<ChatMessage> messages = model.requests().get(0).messages();
        assertEquals(2, messages.size());
        SystemMessage system = assertInstanceOf(SystemMessage.class, messages.get(0));
        assertEquals("the rules", system.text());
        UserMessage user = assertInstanceOf(UserMessage.class, messages.get(1));
        assertEquals("only these facts", user.singleText());
    }

    @Test
    void useCaseWithRealAdapterSendsFactsOnlyPromptAndStoresJavaNumbers() throws IOException {
        // Use case + LangChain4j adapter + fake ChatModel: the whole LLM path without network.
        FakeGoldDemandReader gold = new FakeGoldDemandReader().returning(completeJan15());
        InMemorySummaryStore store = new InMemorySummaryStore();
        model.replyingWith("Peak 99999 MW.");
        new SummarizeDay(gold, writer, store, JUST_AFTER_MADRID_MIDNIGHT_JAN_16).summarize(Optional.of("2025-01-15"));

        String expectedPrompt = SummaryPrompt.build(DailyFacts.from(completeJan15()));
        SystemMessage system =
                (SystemMessage) model.requests().get(0).messages().get(0);
        assertEquals(SummaryPrompt.SYSTEM, system.text());
        UserMessage sent = (UserMessage) model.requests().get(0).messages().get(1);
        assertEquals(expectedPrompt, sent.singleText());

        JsonNode json = new ObjectMapper().readTree(store.objects().get(KEY_JAN_15));
        assertEquals("Peak 99999 MW.", json.get("summary").asText());
        assertEquals(MODEL_ID, json.get("model_id").asText());
        assertEquals(
                21150, json.get("facts").get("max_real_demand").get("demand_mw").asDouble(), 1e-9);
    }

    // Criterion 5: an LLM failure fails the call.

    @Test
    void propagatesModelFailure() {
        model.failingWith(new RuntimeException("ThrottlingException"));

        RuntimeException e = assertThrows(RuntimeException.class, () -> writer.write("rules", "facts"));

        boolean found = false;
        for (Throwable c = e; c != null; c = c.getCause()) {
            found |= c.getMessage() != null && c.getMessage().contains("ThrottlingException");
        }
        assertTrue(found, "original cause must be kept");
    }
}
