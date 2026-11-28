package dev.spainenergy.insights.adapters.out.llm;

import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.spainenergy.insights.ports.GeneratedSummary;
import dev.spainenergy.insights.ports.SummaryWriter;
import java.util.Objects;

/**
 * The LLM port over any LangChain4j {@link ChatModel} (Bedrock in production, a fake in tests). Sends exactly two
 * messages: the instructions as a system message (Converse {@code system} block on Bedrock) and the facts as the user
 * message. Model parameters such as the temperature are the model's defaults, set in the wiring.
 */
public final class LangChain4jSummaryWriter implements SummaryWriter {

    private final ChatModel model;
    private final String modelId;

    public LangChain4jSummaryWriter(ChatModel model, String modelId) {
        this.model = Objects.requireNonNull(model, "model");
        this.modelId = Objects.requireNonNull(modelId, "modelId");
    }

    @Override
    public GeneratedSummary write(String system, String user) {
        ChatRequest request = ChatRequest.builder()
                .messages(SystemMessage.from(system), UserMessage.from(user))
                .build();
        String text = model.chat(request).aiMessage().text();
        return new GeneratedSummary(text, modelId);
    }
}
