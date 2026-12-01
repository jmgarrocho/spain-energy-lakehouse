package dev.spainenergy.ingestion.adapters.in;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import dev.spainenergy.ingestion.adapters.out.aemet.AemetHttpClient;
import dev.spainenergy.ingestion.adapters.out.ree.ReeHttpClient;
import dev.spainenergy.ingestion.adapters.out.s3.S3RawStore;
import dev.spainenergy.ingestion.adapters.out.ssm.SsmParameterApiKey;
import dev.spainenergy.ingestion.application.IngestAemetDay;
import dev.spainenergy.ingestion.application.IngestReeDay;
import dev.spainenergy.ingestion.application.IngestionResult;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.SsmClientBuilder;

/**
 * Lambda entry point. Event: {@code {"source": "ree" | "aemet", "date": "YYYY-MM-DD"}}, both optional. The source
 * defaults to {@code ree} (the daily schedule sends {@code {}}); the date defaults to yesterday in Spain for REE and
 * to today minus {@link IngestAemetDay#PUBLICATION_DELAY_DAYS} for AEMET.
 * Returns {@code {"source": ..., "date": ..., "keys": [...]}}. Any failure is thrown so the invocation fails as a
 * whole.
 */
public final class IngestionHandler implements RequestHandler<Map<String, Object>, Map<String, Object>> {

    static final String BUCKET_ENV = "BUCKET_NAME";
    /** Optional override of the REE API base URL; unset in AWS. Lets the end-to-end test use a local stub. */
    static final String REE_BASE_URL_ENV = "REE_BASE_URL";
    /** Name of the SSM SecureString with the AEMET API key; required only for AEMET events. */
    static final String AEMET_API_KEY_PARAMETER_ENV = "AEMET_API_KEY_PARAMETER";
    /** Optional override of the AEMET API base URL; unset in AWS. */
    static final String AEMET_BASE_URL_ENV = "AEMET_BASE_URL";
    /** Cap on reading the AEMET key from SSM, retries included. */
    static final Duration SSM_API_CALL_TIMEOUT = Duration.ofSeconds(10);

    private final IngestReeDay ree;
    private final Supplier<IngestAemetDay> aemet;

    /** Used by the Lambda runtime: wires the real adapters once per container; AEMET only on its first event. */
    public IngestionHandler() {
        this(defaultWiring());
    }

    /** REE only: an AEMET event fails. */
    public IngestionHandler(IngestReeDay ree) {
        this(ree, () -> {
            throw new IllegalStateException("AEMET ingestion is not configured");
        });
    }

    /** {@code aemet} is called on the first AEMET event only, so REE runs never need the AEMET settings. */
    public IngestionHandler(IngestReeDay ree, Supplier<IngestAemetDay> aemet) {
        this.ree = Objects.requireNonNull(ree, "ree");
        this.aemet = new Lazy<>(Objects.requireNonNull(aemet, "aemet"));
    }

    private IngestionHandler(Wiring wiring) {
        this(wiring.ree(), wiring.aemet());
    }

    @Override
    public Map<String, Object> handleRequest(Map<String, Object> event, Context context) {
        Optional<String> date =
                Optional.ofNullable(event).map(e -> e.get("date")).map(Object::toString);
        String source = Optional.ofNullable(event)
                .map(e -> e.get("source"))
                .map(Object::toString)
                .orElse(IngestReeDay.SOURCE);
        IngestionResult result = switch (source) {
            case IngestReeDay.SOURCE -> ree.ingest(date);
            case IngestAemetDay.SOURCE -> aemet.get().ingest(date);
            default ->
                throw new IllegalArgumentException("Unknown source '" + source + "', expected '" + IngestReeDay.SOURCE
                        + "' or '" + IngestAemetDay.SOURCE + "'");
        };
        if (context != null) {
            context.getLogger().log("Wrote " + result.keys());
        }
        return Map.of("source", result.source(), "date", result.day().toString(), "keys", result.keys());
    }

    private record Wiring(IngestReeDay ree, Supplier<IngestAemetDay> aemet) {}

    private static Wiring defaultWiring() {
        String bucket = System.getenv(BUCKET_ENV);
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalStateException("Environment variable " + BUCKET_ENV + " is required");
        }
        S3Client s3 = S3Client.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .build();
        S3RawStore store = new S3RawStore(s3, bucket);
        IngestReeDay ree = new IngestReeDay(
                new ReeHttpClient(reeBaseUri(System.getenv(REE_BASE_URL_ENV)), ReeHttpClient.DEFAULT_REQUEST_TIMEOUT),
                store,
                Clock.systemUTC());
        return new Wiring(
                ree,
                () -> aemetUseCase(
                        System.getenv(AEMET_API_KEY_PARAMETER_ENV), System.getenv(AEMET_BASE_URL_ENV), store));
    }

    static IngestAemetDay aemetUseCase(String apiKeyParameter, String baseUrl, S3RawStore store) {
        if (apiKeyParameter == null || apiKeyParameter.isBlank()) {
            throw new IllegalStateException(
                    "Environment variable " + AEMET_API_KEY_PARAMETER_ENV + " is required for AEMET events");
        }
        URI base = baseUri(AEMET_BASE_URL_ENV, baseUrl, AemetHttpClient.DEFAULT_BASE_URI);
        SsmClient ssm = ssmClientBuilder().build();
        return new IngestAemetDay(
                new AemetHttpClient(
                        base,
                        AemetHttpClient.DEFAULT_REQUEST_TIMEOUT,
                        new SsmParameterApiKey(ssm, apiKeyParameter.strip())),
                store,
                Clock.systemUTC());
    }

    /**
     * The SSM client for the AEMET key, with a cap on the whole call including SDK retries, so an AEMET run stays
     * near {@code SSM_API_CALL_TIMEOUT} + 2 x 30 s, under the 120 s Lambda timeout (decided in #4).
     */
    static SsmClientBuilder ssmClientBuilder() {
        return SsmClient.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .overrideConfiguration(c -> c.apiCallTimeout(SSM_API_CALL_TIMEOUT));
    }

    /** {@link ReeHttpClient#DEFAULT_BASE_URI} unless {@code value} is set; a value that is not an absolute http(s) URL, or has a query or
     * fragment (the client appends the dataset path and its own query), fails. */
    static URI reeBaseUri(String value) {
        return baseUri(REE_BASE_URL_ENV, value, ReeHttpClient.DEFAULT_BASE_URI);
    }

    /** {@code fallback} unless {@code value} is set; same rules as {@link #reeBaseUri}. */
    static URI baseUri(String envName, String value, URI fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        URI uri;
        try {
            uri = URI.create(value.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Environment variable " + envName + " is not a valid URL", e);
        }
        String scheme = uri.getScheme();
        if (uri.getHost() == null
                || !("http".equals(scheme) || "https".equals(scheme))
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IllegalStateException("Environment variable " + envName
                    + " must be an absolute http(s) URL without query or fragment: " + value);
        }
        return uri;
    }

    /** Calls the delegate once it succeeds, then returns the same value; a failure is retried on the next call. */
    private static final class Lazy<T> implements Supplier<T> {
        private final Supplier<T> delegate;
        private T value;

        Lazy(Supplier<T> delegate) {
            this.delegate = delegate;
        }

        @Override
        public synchronized T get() {
            if (value == null) {
                value = Objects.requireNonNull(delegate.get(), "AEMET use case");
            }
            return value;
        }
    }
}
