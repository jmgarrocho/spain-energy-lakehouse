package dev.spainenergy.insights.adapters.in;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.ollama.OllamaChatModel;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Story #42, criteria 1 and 2 (and the Trino choice of 3): how {@code InsightsHandler.wiring(env)} picks the LLM
 * and the gold reader from the environment. {@code llm} is {@code bedrock} or {@code ollama}, {@code gold} is
 * {@code athena} or {@code trino}, {@code modelId} is what the summary stores as {@code model_id}. Blank counts as
 * unset. Nothing here builds an AWS client or opens a connection.
 */
class InsightsHandlerEnvWiringTest {

    private static final String BUCKET = "test-lake-bucket";
    private static final String BEDROCK_ID = "eu.anthropic.test-model";
    private static final String OLLAMA_URL = "http://127.0.0.1:11434";
    private static final String OLLAMA_MODEL = "llama3.2:3b";
    private static final String TRINO_URL = "jdbc:trino://127.0.0.1:8080/iceberg/gold";

    private final Map<String, String> env = new HashMap<>();

    private Function<String, String> env() {
        return env::get;
    }

    private Map<String, String> awsEnv() {
        env.put("BUCKET_NAME", BUCKET);
        env.put("BEDROCK_MODEL_ID", BEDROCK_ID);
        return env;
    }

    private Map<String, String> ollamaEnv() {
        env.put("BUCKET_NAME", BUCKET);
        env.put("OLLAMA_BASE_URL", OLLAMA_URL);
        env.put("OLLAMA_MODEL_NAME", OLLAMA_MODEL);
        return env;
    }

    private IllegalStateException wiringFails() {
        return assertThrows(IllegalStateException.class, () -> InsightsHandler.wiring(env()));
    }

    // criterion 1: no local variables -> Bedrock + Athena

    @Test
    void usesBedrockAndAthenaWhenNoLocalVariablesAreSet() {
        awsEnv();

        var wiring = InsightsHandler.wiring(env());

        assertEquals(InsightsHandler.Llm.BEDROCK, wiring.llm());
        assertEquals(InsightsHandler.Gold.ATHENA, wiring.gold());
        assertEquals(BEDROCK_ID, wiring.modelId());
    }

    @Test
    void bedrockStillRequiresBedrockModelId() {
        env.put("BUCKET_NAME", BUCKET);

        IllegalStateException e = wiringFails();

        assertTrue(e.getMessage().contains("BEDROCK_MODEL_ID"), e.getMessage());
    }

    @Test
    void blankBedrockModelIdCountsAsMissing() {
        awsEnv().put("BEDROCK_MODEL_ID", "  ");

        IllegalStateException e = wiringFails();

        assertTrue(e.getMessage().contains("BEDROCK_MODEL_ID"), e.getMessage());
    }

    @Test
    void bucketNameIsAlwaysRequired() {
        env.put("BEDROCK_MODEL_ID", BEDROCK_ID);
        assertTrue(wiringFails().getMessage().contains("BUCKET_NAME"));

        env.clear();
        env.put("OLLAMA_BASE_URL", OLLAMA_URL);
        env.put("OLLAMA_MODEL_NAME", OLLAMA_MODEL);
        env.put("TRINO_JDBC_URL", TRINO_URL);
        assertTrue(wiringFails().getMessage().contains("BUCKET_NAME"));
    }

    @Test
    void blankLocalVariablesCountAsUnset() {
        awsEnv();
        env.put("OLLAMA_BASE_URL", "");
        env.put("OLLAMA_MODEL_NAME", " ");
        env.put("TRINO_JDBC_URL", "");

        var wiring = InsightsHandler.wiring(env());

        assertEquals(InsightsHandler.Llm.BEDROCK, wiring.llm());
        assertEquals(InsightsHandler.Gold.ATHENA, wiring.gold());
        assertEquals(BEDROCK_ID, wiring.modelId());
    }

    // ---------------------------------------------------------------- criterion 2: Ollama

    @Test
    void usesOllamaWhenBaseUrlAndModelNameAreSet() {
        ollamaEnv();

        var wiring = InsightsHandler.wiring(env());

        assertEquals(InsightsHandler.Llm.OLLAMA, wiring.llm());
        assertEquals(InsightsHandler.Gold.ATHENA, wiring.gold(), "the LLM choice does not change the gold reader");
    }

    @Test
    void summaryModelIdIsTheOllamaModelName() {
        ollamaEnv();

        assertEquals(OLLAMA_MODEL, InsightsHandler.wiring(env()).modelId());
    }

    @Test
    void ollamaDoesNotRequireBedrockModelId() {
        ollamaEnv();
        env.remove("BEDROCK_MODEL_ID");

        var wiring = InsightsHandler.wiring(env());

        assertEquals(InsightsHandler.Llm.OLLAMA, wiring.llm());
    }

    @Test
    void ollamaWinsOverALeftoverBedrockModelId() {
        ollamaEnv().put("BEDROCK_MODEL_ID", BEDROCK_ID);

        var wiring = InsightsHandler.wiring(env());

        assertEquals(InsightsHandler.Llm.OLLAMA, wiring.llm());
        assertEquals(OLLAMA_MODEL, wiring.modelId());
    }

    @Test
    void ollamaBaseUrlWithoutModelNameFailsNamingTheMissingVariable() {
        ollamaEnv().remove("OLLAMA_MODEL_NAME");
        env.put("BEDROCK_MODEL_ID", BEDROCK_ID); // a valid Bedrock fallback must not hide the half-set Ollama pair

        IllegalStateException e = wiringFails();

        assertTrue(e.getMessage().contains("OLLAMA_MODEL_NAME"), e.getMessage());
    }

    @Test
    void ollamaModelNameWithoutBaseUrlFailsNamingTheMissingVariable() {
        ollamaEnv().remove("OLLAMA_BASE_URL");
        env.put("BEDROCK_MODEL_ID", BEDROCK_ID);

        IllegalStateException e = wiringFails();

        assertTrue(e.getMessage().contains("OLLAMA_BASE_URL"), e.getMessage());
    }

    @Test
    void blankOllamaModelNameWithBaseUrlFails() {
        ollamaEnv().put("OLLAMA_MODEL_NAME", "   ");

        IllegalStateException e = wiringFails();

        assertTrue(e.getMessage().contains("OLLAMA_MODEL_NAME"), e.getMessage());
    }

    @Test
    void ollamaModelIsAnOllamaChatModelWithTemperatureZeroAndTheSameTokenCap() {
        // Port 1 on loopback: building the model must not connect, so nothing needs to listen there.
        ChatModel model = InsightsHandler.ollamaModel("http://127.0.0.1:1", OLLAMA_MODEL);

        assertInstanceOf(OllamaChatModel.class, model);
        ChatRequestParameters defaults = model.defaultRequestParameters();
        assertEquals(0.0, defaults.temperature());
        assertEquals(400, defaults.maxOutputTokens());
        assertEquals(OLLAMA_MODEL, defaults.modelName());
    }

    // ---------------------------------------------------------------- criterion 3: Trino

    @Test
    void usesTrinoWhenTrinoJdbcUrlIsSet() {
        awsEnv().put("TRINO_JDBC_URL", TRINO_URL);

        var wiring = InsightsHandler.wiring(env());

        assertEquals(InsightsHandler.Gold.TRINO, wiring.gold());
        assertEquals(InsightsHandler.Llm.BEDROCK, wiring.llm(), "the gold choice does not change the LLM");
    }

    @Test
    void fullyLocalWiringIsOllamaAndTrinoWithoutBedrockModelId() {
        ollamaEnv().put("TRINO_JDBC_URL", TRINO_URL);

        var wiring = InsightsHandler.wiring(env());

        assertEquals(InsightsHandler.Llm.OLLAMA, wiring.llm());
        assertEquals(InsightsHandler.Gold.TRINO, wiring.gold());
        assertEquals(OLLAMA_MODEL, wiring.modelId());
    }

    @Test
    void trinoUrlParametersNeverReachAnErrorMessage() {
        assertEquals(
                "jdbc:trino://trino:8080/iceberg",
                InsightsHandler.withoutParameters("jdbc:trino://trino:8080/iceberg?user=a&password=secret"));
        assertEquals(
                "jdbc:trino://trino:8080/iceberg",
                InsightsHandler.withoutParameters("jdbc:trino://trino:8080/iceberg"));
    }
}
