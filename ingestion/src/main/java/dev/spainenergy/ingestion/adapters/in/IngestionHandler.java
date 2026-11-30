package dev.spainenergy.ingestion.adapters.in;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import dev.spainenergy.ingestion.adapters.out.ree.ReeHttpClient;
import dev.spainenergy.ingestion.adapters.out.s3.S3RawStore;
import dev.spainenergy.ingestion.application.IngestReeDay;
import dev.spainenergy.ingestion.application.IngestionResult;
import java.net.URI;
import java.time.Clock;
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
    /** Optional override of the REE API base URL; unset in AWS. Lets the end-to-end test use a local stub. */
    static final String REE_BASE_URL_ENV = "REE_BASE_URL";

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
        IngestionResult result = useCase.ingest(date);
        if (context != null) {
            context.getLogger().log("Wrote " + result.keys());
        }
        return Map.of("date", result.day().toString(), "keys", result.keys());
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
                new ReeHttpClient(reeBaseUri(System.getenv(REE_BASE_URL_ENV)), ReeHttpClient.DEFAULT_REQUEST_TIMEOUT),
                new S3RawStore(s3, bucket),
                Clock.systemUTC());
    }

    /** {@link ReeHttpClient#DEFAULT_BASE_URI} unless {@code value} is set; a value that is not an absolute http(s) URL, or has a query or
     * fragment (the client appends the dataset path and its own query), fails. */
    static URI reeBaseUri(String value) {
        if (value == null || value.isBlank()) {
            return ReeHttpClient.DEFAULT_BASE_URI;
        }
        URI uri;
        try {
            uri = URI.create(value.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Environment variable " + REE_BASE_URL_ENV + " is not a valid URL", e);
        }
        String scheme = uri.getScheme();
        if (uri.getHost() == null
                || !("http".equals(scheme) || "https".equals(scheme))
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IllegalStateException("Environment variable " + REE_BASE_URL_ENV
                    + " must be an absolute http(s) URL without query or fragment: " + value);
        }
        return uri;
    }
}
