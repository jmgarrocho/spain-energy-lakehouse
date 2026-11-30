package dev.spainenergy.ingestion.adapters.out.ree;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.adapters.out.http.BoundedExchange;
import dev.spainenergy.ingestion.ports.RawResponse;
import dev.spainenergy.ingestion.ports.ReeDataSource;
import dev.spainenergy.ingestion.ports.ReeDataset;
import dev.spainenergy.ingestion.ports.SourceUnavailableException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Objects;

/**
 * REE REData API client. The API takes local (Spain) times, so a day is always {@code T00:00}–{@code T23:59},
 * which also covers the 23 h and 25 h DST days. Docs: https://www.ree.es/en/datos/apidatos
 */
public final class ReeHttpClient implements ReeDataSource {

    public static final URI DEFAULT_BASE_URI = URI.create("https://apidatos.ree.es/en/datos");
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final URI baseUri;
    private final Duration requestTimeout;
    private final HttpClient http;

    public ReeHttpClient(URI baseUri, Duration requestTimeout) {
        this.baseUri = Objects.requireNonNull(baseUri, "baseUri");
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
        this.http = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Override
    public RawResponse fetch(ReeDataset dataset, SpanishDay day) {
        URI uri = requestUri(dataset, day);
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<byte[]> response;
        try {
            response = BoundedExchange.send(http, request, requestTimeout);
        } catch (HttpTimeoutException e) {
            throw failure(dataset, day, "timeout after " + requestTimeout, e);
        } catch (IOException e) {
            throw failure(dataset, day, "I/O error: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failure(dataset, day, "interrupted", e);
        }
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw failure(dataset, day, "HTTP status " + status, null);
        }
        byte[] body = response.body();
        if (body == null || body.length == 0) {
            throw failure(dataset, day, "empty body (HTTP status " + status + ")", null);
        }
        return new RawResponse(body);
    }

    URI requestUri(ReeDataset dataset, SpanishDay day) {
        String base = baseUri.toString().replaceAll("/+$", "");
        return URI.create("%s/%s?start_date=%sT00:00&end_date=%sT23:59&time_trunc=hour"
                .formatted(base, dataset.path(), day.date(), day.date()));
    }

    private static SourceUnavailableException failure(
            ReeDataset dataset, SpanishDay day, String reason, Throwable cause) {
        String message = "REE dataset %s for %s failed: %s".formatted(dataset.path(), day, reason);
        return cause == null ? new SourceUnavailableException(message) : new SourceUnavailableException(message, cause);
    }
}
