package dev.spainenergy.insights.adapters.in;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import dev.langchain4j.model.bedrock.BedrockChatModel;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.spainenergy.insights.adapters.out.athena.AthenaGoldReader;
import dev.spainenergy.insights.adapters.out.llm.LangChain4jSummaryWriter;
import dev.spainenergy.insights.adapters.out.s3.S3SummaryStore;
import dev.spainenergy.insights.application.SummarizeDay;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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

    private static SummarizeDay defaultUseCase() {
        String bucket = required(BUCKET_ENV);
        String modelId = required(MODEL_ID_ENV);
        String workgroup = Optional.ofNullable(System.getenv(WORKGROUP_ENV))
                .filter(s -> !s.isBlank())
                .orElse("primary");
        String outputLocation = Optional.ofNullable(System.getenv(OUTPUT_LOCATION_ENV))
                .filter(s -> !s.isBlank())
                .orElse(null);

        AthenaClient athena = AthenaClient.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();
        S3Client s3 = S3Client.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();
        BedrockRuntimeClient bedrock = BedrockRuntimeClient.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallTimeout(BEDROCK_CALL_TIMEOUT)
                        .build())
                .build();
        BedrockChatModel model = BedrockChatModel.builder()
                .client(bedrock)
                .modelId(modelId)
                // Temperature 0: the same facts should give the same wording as far as the model allows.
                .defaultRequestParameters(ChatRequestParameters.builder()
                        .temperature(0.0)
                        .maxOutputTokens(400)
                        .build())
                // One retry layer only (the SDK's, inside BEDROCK_CALL_TIMEOUT); Step Functions retries the step.
                .maxRetries(0)
                .build();

        return new SummarizeDay(
                new AthenaGoldReader(athena, workgroup, outputLocation, ATHENA_POLL_INTERVAL, ATHENA_MAX_POLLS),
                new LangChain4jSummaryWriter(model, modelId),
                new S3SummaryStore(s3, bucket),
                Clock.systemUTC());
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Environment variable " + name + " is required");
        }
        return value;
    }
}
