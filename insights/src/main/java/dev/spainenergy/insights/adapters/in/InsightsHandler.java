package dev.spainenergy.insights.adapters.in;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import dev.langchain4j.model.bedrock.BedrockChatModel;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.spainenergy.insights.adapters.out.athena.AthenaGoldReader;
import dev.spainenergy.insights.adapters.out.llm.LangChain4jSummaryWriter;
import dev.spainenergy.insights.adapters.out.s3.S3SummaryStore;
import dev.spainenergy.insights.adapters.out.trino.TrinoGoldReader;
import dev.spainenergy.insights.application.SummarizeDay;
import dev.spainenergy.insights.ports.GoldDemandReader;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Lambda entry point. Event: {@code {"date": "YYYY-MM-DD"}} (optional; default is yesterday in Spain).
 * Returns {@code {"date": ..., "key": ...}}. Any failure is thrown so the invocation fails as a whole.
 */
public final class InsightsHandler implements RequestHandler<Map<String, Object>, Map<String, Object>> {

    static final String BUCKET_ENV = "BUCKET_NAME";
    static final String WORKGROUP_ENV = "ATHENA_WORKGROUP";
    static final String OUTPUT_LOCATION_ENV = "ATHENA_OUTPUT_LOCATION";
    static final String MODEL_ID_ENV = "BEDROCK_MODEL_ID";
    static final String OLLAMA_BASE_URL_ENV = "OLLAMA_BASE_URL";
    static final String OLLAMA_MODEL_NAME_ENV = "OLLAMA_MODEL_NAME";
    static final String TRINO_JDBC_URL_ENV = "TRINO_JDBC_URL";

    /** The summary is asked to be at most 120 words; the same cap for Bedrock and Ollama. */
    static final int MAX_OUTPUT_TOKENS = 400;

    /**
     * Ollama on CPU in Docker (local demo): a first call also loads the model. Below the Lambda's 3 min timeout so a
     * slow model fails with a clear error, not a bare Lambda timeout (unverified timings).
     */
    private static final Duration OLLAMA_TIMEOUT = Duration.ofSeconds(150);

    private static final String TRINO_USER = "insights";

    /**
     * Upper bound for the Bedrock call, SDK retries included; a short summary takes a few seconds (unverified). Only
     * the SDK retries: LangChain4j's own retries are off ({@code maxRetries(0)}, its default is 2), so the worst case
     * is ~60 s here plus ~60 s of Athena polling, about 2 min in all (decided in #12).
     */
    private static final Duration BEDROCK_CALL_TIMEOUT = Duration.ofSeconds(60);

    private static final Duration ATHENA_POLL_INTERVAL = Duration.ofSeconds(1);

    /** About 60 s of waiting for Athena; a one-partition gold query takes a few seconds (unverified). */
    private static final int ATHENA_MAX_POLLS = 60;

    private final SummarizeDay useCase;

    /** Used by the Lambda runtime: wires the real adapters once per container. */
    public InsightsHandler() {
        this(defaultUseCase());
    }

    public InsightsHandler(SummarizeDay useCase) {
        this.useCase = Objects.requireNonNull(useCase, "useCase");
    }

    @Override
    public Map<String, Object> handleRequest(Map<String, Object> event, Context context) {
        Optional<String> date =
                Optional.ofNullable(event).map(e -> e.get("date")).map(Object::toString);
        SummarizeDay.Result result = useCase.summarize(date);
        if (context != null) {
            context.getLogger().log("Wrote " + result.key());
            if (!result.unverifiedNumbers().isEmpty()) {
                context.getLogger()
                        .log("WARN numbers in the summary not found in the facts: " + result.unverifiedNumbers());
            }
        }
        return Map.of("date", result.day().toString(), "key", result.key());
    }

    /** The LLM behind the summary: Bedrock in AWS, Ollama in the local demo. */
    enum Llm {
        BEDROCK,
        OLLAMA
    }

    /** The engine that reads gold: Athena in AWS, Trino in the local demo. */
    enum Gold {
        ATHENA,
        TRINO
    }

    /**
     * Which adapters the environment selects; {@code modelId} is what each summary records as {@code model_id}. Enums,
     * not strings, so every choice is handled by an exhaustive {@code switch} (decided in #42 review).
     */
    record Wiring(Llm llm, Gold gold, String modelId) {}

    /**
     * Chooses the adapters from the environment. With no local variables it is Bedrock + Athena, as deployed in AWS.
     * {@code OLLAMA_BASE_URL} with {@code OLLAMA_MODEL_NAME} selects Ollama (then {@code BEDROCK_MODEL_ID} is not
     * needed; one without the other fails); {@code TRINO_JDBC_URL} selects Trino. Both are for the local demo (#42).
     * A blank value counts as unset. {@code BUCKET_NAME} is always required.
     */
    static Wiring wiring(Function<String, String> env) {
        required(env, BUCKET_ENV);
        Optional<String> ollamaUrl = optional(env, OLLAMA_BASE_URL_ENV);
        Optional<String> ollamaModel = optional(env, OLLAMA_MODEL_NAME_ENV);
        if (ollamaUrl.isPresent() != ollamaModel.isPresent()) {
            String missing = ollamaUrl.isPresent() ? OLLAMA_MODEL_NAME_ENV : OLLAMA_BASE_URL_ENV;
            throw new IllegalStateException("Environment variable " + missing + " is required when "
                    + (ollamaUrl.isPresent() ? OLLAMA_BASE_URL_ENV : OLLAMA_MODEL_NAME_ENV)
                    + " is set (Ollama needs both)");
        }
        Gold gold = optional(env, TRINO_JDBC_URL_ENV).isPresent() ? Gold.TRINO : Gold.ATHENA;
        if (ollamaModel.isPresent()) {
            return new Wiring(Llm.OLLAMA, gold, ollamaModel.get());
        }
        return new Wiring(Llm.BEDROCK, gold, required(env, MODEL_ID_ENV));
    }

    /**
     * The local demo's model: same temperature (0) and output cap as Bedrock, no LangChain4j retries. Building it
     * makes no network call; the timeout covers a CPU-only first call that also loads the model (unverified).
     */
    static ChatModel ollamaModel(String baseUrl, String modelName) {
        return OllamaChatModel.builder()
                .baseUrl(baseUrl)
                .modelName(modelName)
                .temperature(0.0)
                .numPredict(MAX_OUTPUT_TOKENS)
                .timeout(OLLAMA_TIMEOUT)
                .maxRetries(0)
                .build();
    }

    private static SummarizeDay defaultUseCase() {
        Function<String, String> env = System::getenv;
        Wiring wiring = wiring(env);
        S3Client s3 = S3Client.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();
        GoldDemandReader gold = switch (wiring.gold()) {
            case TRINO -> trinoReader(required(env, TRINO_JDBC_URL_ENV));
            case ATHENA -> athenaReader(env);
        };
        ChatModel model = switch (wiring.llm()) {
            case OLLAMA -> ollamaModel(required(env, OLLAMA_BASE_URL_ENV), wiring.modelId());
            case BEDROCK -> bedrockModel(wiring.modelId());
        };
        return new SummarizeDay(
                gold,
                new LangChain4jSummaryWriter(model, wiring.modelId()),
                new S3SummaryStore(s3, required(env, BUCKET_ENV)),
                Clock.systemUTC());
    }

    private static GoldDemandReader athenaReader(Function<String, String> env) {
        String workgroup = optional(env, WORKGROUP_ENV).orElse("primary");
        String outputLocation = optional(env, OUTPUT_LOCATION_ENV).orElse(null);
        AthenaClient athena = AthenaClient.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();
        return new AthenaGoldReader(athena, workgroup, outputLocation, ATHENA_POLL_INTERVAL, ATHENA_MAX_POLLS);
    }

    /** Trino needs a user name; it is only a label here (the demo's Trino has no authentication). */
    private static GoldDemandReader trinoReader(String jdbcUrl) {
        return new TrinoGoldReader(() -> {
            try {
                return DriverManager.getConnection(jdbcUrl, TRINO_USER, null);
            } catch (SQLException e) {
                throw new IllegalStateException(
                        "Cannot connect to Trino at " + withoutParameters(jdbcUrl) + ": " + e.getMessage(), e);
            }
        });
    }

    /**
     * The JDBC URL without its {@code ?} parameters, which may hold a password: only this part goes into an error
     * message (decided in #42 review).
     */
    static String withoutParameters(String jdbcUrl) {
        int query = jdbcUrl.indexOf('?');
        return query < 0 ? jdbcUrl : jdbcUrl.substring(0, query);
    }

    private static ChatModel bedrockModel(String modelId) {
        BedrockRuntimeClient bedrock = BedrockRuntimeClient.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallTimeout(BEDROCK_CALL_TIMEOUT)
                        .build())
                .build();
        return BedrockChatModel.builder()
                .client(bedrock)
                .modelId(modelId)
                // Temperature 0: the same facts should give the same wording as far as the model allows.
                .defaultRequestParameters(ChatRequestParameters.builder()
                        .temperature(0.0)
                        .maxOutputTokens(MAX_OUTPUT_TOKENS)
                        .build())
                // One retry layer only (the SDK's, inside BEDROCK_CALL_TIMEOUT); Step Functions retries the step.
                .maxRetries(0)
                .build();
    }

    private static Optional<String> optional(Function<String, String> env, String name) {
        return Optional.ofNullable(env.apply(name)).filter(s -> !s.isBlank());
    }

    private static String required(Function<String, String> env, String name) {
        return optional(env, name)
                .orElseThrow(() -> new IllegalStateException("Environment variable " + name + " is required"));
    }
}
