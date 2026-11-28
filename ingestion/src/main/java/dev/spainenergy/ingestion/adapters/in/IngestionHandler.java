package dev.spainenergy.ingestion.adapters.in;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.adapters.out.ree.ReeHttpClient;
import dev.spainenergy.ingestion.adapters.out.s3.S3RawStore;
import dev.spainenergy.ingestion.application.IngestReeDay;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Lambda entry point. Event: {@code {"date": "YYYY-MM-DD"}} (optional; default is yesterday in Spain).
 * Returns {@code {"date": ..., "keys": [...]}}. Any failure is thrown so the invocation fails as a whole.
 */
public final class IngestionHandler implements RequestHandler<Map<String, Object>, Map<String, Object>> {

    static final String BUCKET_ENV = "BUCKET_NAME";

    private final IngestReeDay useCase;

    /** Used by the Lambda runtime: wires the real adapters once per container. */
    public IngestionHandler() {
        this(defaultUseCase());
    }

    public IngestionHandler(IngestReeDay useCase) {
        this.useCase = Objects.requireNonNull(useCase, "useCase");
    }

    @Override
    public Map<String, Object> handleRequest(Map<String, Object> event, Context context) {
        Optional<String> date =
                Optional.ofNullable(event).map(e -> e.get("date")).map(Object::toString);
        SpanishDay day = useCase.resolveDay(date);
        List<String> keys = useCase.ingest(day);
        if (context != null) {
            context.getLogger().log("Wrote " + keys);
        }
        return Map.of("date", day.toString(), "keys", keys);
    }

    private static IngestReeDay defaultUseCase() {
        String bucket = System.getenv(BUCKET_ENV);
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalStateException("Environment variable " + BUCKET_ENV + " is required");
        }
        S3Client s3 = S3Client.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();
        return new IngestReeDay(
                new ReeHttpClient(ReeHttpClient.DEFAULT_BASE_URI, ReeHttpClient.DEFAULT_REQUEST_TIMEOUT),
                new S3RawStore(s3, bucket),
                Clock.systemUTC());
    }
}
