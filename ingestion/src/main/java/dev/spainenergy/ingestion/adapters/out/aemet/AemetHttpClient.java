package dev.spainenergy.ingestion.adapters.out.aemet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.adapters.out.http.BoundedExchange;
import dev.spainenergy.ingestion.ports.AemetDataSource;
import dev.spainenergy.ingestion.ports.AemetDataset;
import dev.spainenergy.ingestion.ports.RawResponse;
import dev.spainenergy.ingestion.ports.SourceUnavailableException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * AEMET OpenData client. Every request is two steps: the API answers {@code {"descripcion", "estado", "datos",
 * "metadatos"}}, and {@code datos} is a temporary URL (about 5 minutes) with the actual file. No data for the
 * request comes back as {@code estado} 404 "No hay datos que satisfagan esos criterios"; the rate limit is 40
 * requests per minute per key ({@code estado} 429).
 * Sources: OpenAPI spec https://opendata.aemet.es/AEMET_OpenData_specification.json (key in the {@code api_key}
 * header) and the OpenData FAQ v1.4 (questions 2.1, 3.5, 3.6).
 */
public final class AemetHttpClient implements AemetDataSource {

    public static final URI DEFAULT_BASE_URI = URI.create("https://opendata.aemet.es/opendata/api");
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final URI baseUri;
    private final Duration requestTimeout;
    private final Supplier<String> apiKey;
    private final HttpClient http;

    public AemetHttpClient(URI baseUri, Duration requestTimeout, Supplier<String> apiKey) {
        this.baseUri = Objects.requireNonNull(baseUri, "baseUri");
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
        this.apiKey = Objects.requireNonNull(apiKey, "apiKey");
        this.http = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                // Never follow redirects: the JDK client copies the api_key header to a redirect on another host
                // (checked on JDK 21 in #4), and a redirected data URL would skip the same-host check. A 3xx fails.
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public RawResponse fetch(AemetDataset dataset, SpanishDay day) {
        URI dataUri = dataUri(dataset, day);
        // The data URL is short-lived and carries its own token, so the API key is not sent there (unverified
        // whether AEMET would require it; the FAQ opens it in a plain browser tab).
        HttpResponse<byte[]> data = send(dataset, day, HttpRequest.newBuilder(dataUri), "data file");
        int status = data.statusCode();
        if (status < 200 || status >= 300) {
            throw failure(dataset, day, "data file HTTP status " + status, null);
        }
        byte[] body = data.body();
        if (body == null || body.length == 0) {
            throw failure(dataset, day, "empty data file (HTTP status " + status + ")", null);
        }
        if (!looksLikeJsonArray(body)) {
            // An expired or missing file comes back as a {"descripcion", "estado"} object, not the array of rows.
            throw failure(dataset, day, "data file is not a JSON array: " + describe(data), null);
        }
        return new RawResponse(body);
    }

    /** First step: asks for the data and returns the {@code datos} URL. */
    private URI dataUri(AemetDataset dataset, SpanishDay day) {
        HttpRequest.Builder request = HttpRequest.newBuilder(requestUri(dataset, day))
                .header("Accept", "application/json")
                .header("api_key", apiKey.get());
        HttpResponse<byte[]> response = send(dataset, day, request, "request");
        int status = response.statusCode();
        JsonNode json = parse(response);
        if (status < 200 || status >= 300) {
            throw failure(dataset, day, "HTTP status " + status + describe(json), null);
        }
        if (json == null || !json.isObject()) {
            throw failure(dataset, day, "response is not a JSON object (HTTP status " + status + ")", null);
        }
        JsonNode estado = json.get("estado");
        if (estado == null || !estado.canConvertToInt() || estado.asInt() != 200) {
            throw failure(
                    dataset, day, "estado " + (estado == null ? "missing" : estado.asText()) + describe(json), null);
        }
        JsonNode datos = json.get("datos");
        if (datos == null || !datos.isTextual() || datos.asText().isBlank()) {
            throw failure(dataset, day, "no datos URL in the response" + describe(json), null);
        }
        URI uri;
        try {
            uri = URI.create(datos.asText().strip());
        } catch (IllegalArgumentException e) {
            throw failure(dataset, day, "datos is not a valid URL: " + datos.asText(), e);
        }
        // The URL comes from a response body: only follow it to the API's own scheme and host (AEMET serves the
        // files from the same host, under /opendata/sh/, FAQ v1.4 question 3.6), never elsewhere or down to http.
        if (!baseUri.getScheme().equalsIgnoreCase(String.valueOf(uri.getScheme()))
                || uri.getHost() == null
                || !uri.getHost().equalsIgnoreCase(baseUri.getHost())) {
            throw failure(
                    dataset,
                    day,
                    "datos URL is not on " + baseUri.getScheme() + "://" + baseUri.getHost() + ": " + datos.asText(),
                    null);
        }
        return uri;
    }

    URI requestUri(AemetDataset dataset, SpanishDay day) {
        String base = baseUri.toString().replaceAll("/+$", "");
        // One day, as AEMET writes dates (AAAA-MM-DDTHH:MM:SSUTC); colons encoded as in the Swagger UI's request URL.
        return URI.create("%s/%s/fechaini/%sT00%%3A00%%3A00UTC/fechafin/%sT23%%3A59%%3A59UTC/todasestaciones"
                .formatted(base, dataset.path(), day.date(), day.date()));
    }

    private HttpResponse<byte[]> send(AemetDataset dataset, SpanishDay day, HttpRequest.Builder builder, String step) {
        HttpRequest request = builder.timeout(requestTimeout).GET().build();
        try {
            return BoundedExchange.send(http, request, requestTimeout);
        } catch (HttpTimeoutException e) {
            throw failure(dataset, day, step + " timeout after " + requestTimeout, e);
        } catch (IOException e) {
            throw failure(dataset, day, step + " I/O error: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failure(dataset, day, step + " interrupted", e);
        }
    }

    /**
     * Reads a JSON envelope, or null if it is not JSON. Decoded with the charset of {@code Content-Type}, else
     * ISO-8859-1: AEMET is reported to answer in ISO-8859-15 (unverified), and a non-ASCII {@code descripcion}
     * such as "Éxito" would make a UTF-8 parse fail. ISO-8859-1 never fails to decode, and the JSON structure and
     * the {@code datos} URL are ASCII either way.
     */
    private static JsonNode parse(HttpResponse<byte[]> response) {
        byte[] body = response.body();
        if (body == null || body.length == 0) {
            return null;
        }
        try {
            return JSON.readTree(new String(body, charset(response)));
        } catch (IOException e) {
            return null;
        }
    }

    static Charset charset(HttpResponse<?> response) {
        return response.headers()
                .firstValue("Content-Type")
                .flatMap(AemetHttpClient::charsetParameter)
                .orElse(StandardCharsets.ISO_8859_1);
    }

    private static Optional<Charset> charsetParameter(String contentType) {
        for (String part : contentType.split(";")) {
            String[] pair = part.strip().split("=", 2);
            if (pair.length == 2 && pair[0].strip().equalsIgnoreCase("charset")) {
                try {
                    return Optional.of(Charset.forName(pair[1].strip().replace("\"", "")));
                } catch (IllegalArgumentException e) {
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }

    /** AEMET's own explanation, when the body has one. */
    private static String describe(JsonNode json) {
        if (json == null || !json.isObject() || !json.hasNonNull("descripcion")) {
            return "";
        }
        return " (" + json.get("descripcion").asText().strip() + ")";
    }

    private static String describe(HttpResponse<byte[]> response) {
        String descripcion = describe(parse(response));
        return descripcion.isEmpty() ? response.body().length + " bytes" : descripcion.strip();
    }

    /** First and last non-blank bytes are {@code [} and {@code ]}: rows, not an error object or a cut file. */
    private static boolean looksLikeJsonArray(byte[] body) {
        int first = 0;
        while (first < body.length && isBlank(body[first])) {
            first++;
        }
        int last = body.length - 1;
        while (last > first && isBlank(body[last])) {
            last--;
        }
        return first < last && body[first] == '[' && body[last] == ']';
    }

    private static boolean isBlank(byte b) {
        return b == ' ' || b == '\n' || b == '\r' || b == '\t';
    }

    private static SourceUnavailableException failure(
            AemetDataset dataset, SpanishDay day, String reason, Throwable cause) {
        String message = "AEMET dataset %s for %s failed: %s".formatted(dataset.path(), day, reason);
        return cause == null ? new SourceUnavailableException(message) : new SourceUnavailableException(message, cause);
    }
}
