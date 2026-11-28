package dev.spainenergy.insights.adapters.out.llm;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.ArrayList;
import java.util.List;

/**
 * Hand-written LangChain4j {@link ChatModel}: records every request and answers in memory, so no network is ever used.
 * Only {@code doChat} is implemented; the default {@code chat(ChatRequest)} of the interface delegates to it.
 */
public final class FakeChatModel implements ChatModel {

    private final List<ChatRequest> requests = new ArrayList<>();
    private String reply = "A calm winter day.";
    private RuntimeException failure;

    public FakeChatModel replyingWith(String text) {
        this.reply = text;
        this.failure = null;
        return this;
    }

    public FakeChatModel failingWith(RuntimeException exception) {
        this.failure = exception;
        return this;
    }

    @Override
    public ChatResponse doChat(ChatRequest request) {
        requests.add(request);
        if (failure != null) {
            throw failure;
        }
        return ChatResponse.builder().aiMessage(AiMessage.from(reply)).build();
    }

    public List<ChatRequest> requests() {
        return List.copyOf(requests);
    }
}
