package dev.spainenergy.ingestion.adapters.out.aemet;

import static dev.spainenergy.ingestion.testing.Fixtures.aemetBody;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.ports.AemetDataset;
import dev.spainenergy.ingestion.ports.SourceUnavailableException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Story #4 against a local JDK HttpServer on 127.0.0.1 playing both AEMET steps: the metadata call under
 * {@code /opendata/api/...} (answers {@code estado}, {@code descripcion}, {@code datos}) and the {@code datos}
 * download under {@code /opendata/sh/...}. No internet.
 */
class AemetHttpClientTest {

    private static final String BASE_PATH = "/opendata/api";
    private static final String DATOS_PATH = "/opendata/sh/a1b2c3d4";
    private static final String API_KEY = "test-api-key-123";
    private static final Duration SHORT_TIMEOUT = Duration.ofMillis(300);

    private record Request(String method, String path, String apiKey) {}

    private HttpServer server;
    private ExecutorService executor;
    private final CountDownLatch releaseSlowHandlers = new CountDownLatch(1);
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger apiKeyReads = new AtomicInteger();

    // First call (metadata).
    private volatile int metaStatus = 200;
    private volatile String metaBody; // null -> default success body pointing to DATOS_PATH
    private volatile long metaDelayMillis = 0;
    private volatile byte[] metaRawBody; // non-null -> these exact bytes instead of metaBody
    private volatile String metaContentType; // non-null -> Content-Type header on the first call
    private volatile String metaLocation; // non-null -> Location header on the first call

    // Second call (datos).
    private volatile int datosStatus = 200;
    private volatile byte[] datosBody = aemetBody("default");
    private volatile long datosDelayMillis = 0;
    private volatile String datosLocation; // non-null -> Location header on the datos download

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stopServer() throws InterruptedException {
        releaseSlowHandlers.countDown();
        server.stop(0);
        executor.shutdownNow();
        executor.awaitTermination(2, TimeUnit.SECONDS);
    }

    private String origin() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private String datosUrl() {
        return origin() + DATOS_PATH;
    }

    private static String meta(int estado, String descripcion, String datos) {
        StringBuilder sb =
                new StringBuilder("{\n  \"descripcion\" : \"" + descripcion + "\",\n  \"estado\" : " + estado);
        if (datos != null) {
            sb.append(",\n  \"datos\" : \"")
                    .append(datos)
                    .append("\",\n  \"metadatos\" : \"")
                    .append(datos)
                    .append("-meta\"");
        }
        return sb.append("\n}").toString();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        requests.add(new Request(
                exchange.getRequestMethod(), path, exchange.getRequestHeaders().getFirst("api_key")));
        try {
            boolean datos = path.equals(DATOS_PATH);
            long delay = datos ? datosDelayMillis : metaDelayMillis;
            if (delay > 0) {
                releaseSlowHandlers.await(delay, TimeUnit.MILLISECONDS);
            }
            int status;
            byte[] payload;
            if (datos) {
                status = datosStatus;
                payload = datosBody;
            } else {
                status = metaStatus;
                String body = metaBody != null ? metaBody : meta(200, "exito", datosUrl());
                payload = metaRawBody != null ? metaRawBody : body.getBytes(StandardCharsets.UTF_8);
                if (metaContentType != null) {
                    exchange.getResponseHeaders().add("Content-Type", metaContentType);
                }
            }
            String location = datos ? datosLocation : metaLocation;
            if (location != null) {
                exchange.getResponseHeaders().add("Location", location);
            }
            exchange.sendResponseHeaders(status, payload.length == 0 ? -1 : payload.length);
            if (payload.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payload);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // client gave up (timeout tests)
        } finally {
            exchange.close();
        }
    }

    private AemetHttpClient client(Duration timeout) {
        return new AemetHttpClient(URI.create(origin() + BASE_PATH), timeout, () -> {
            apiKeyReads.incrementAndGet();
            return API_KEY;
        });
    }

    private AemetHttpClient client() {
        return client(Duration.ofSeconds(5));
    }

    private byte[] fetch(String date) {
        return client().fetch(AemetDataset.DAILY_CLIMATOLOGY, SpanishDay.parse(date))
                .body();
    }

    private SourceUnavailableException fetchFails(Duration timeout) {
        return assertThrows(
                SourceUnavailableException.class,
                () -> client(timeout).fetch(AemetDataset.DAILY_CLIMATOLOGY, SpanishDay.parse("2026-10-20")));
    }

    private SourceUnavailableException fetchFails() {
        return fetchFails(Duration.ofSeconds(5));
    }

    private static String expectedMetaPath(String date) {
        return BASE_PATH + "/valores/climatologicos/diarios/datos/fechaini/" + date + "T00:00:00UTC/fechafin/" + date
                + "T23:59:59UTC/todasestaciones";
    }

    // Criterion 1: metadata request (path, UTC range, api_key header), then datos download, bytes unchanged.

    @Test
    void requestsDailyClimatologyForUtcRangeWithApiKeyHeader() {
        fetch("2026-10-20");

        Request first = requests.get(0);
        assertEquals("GET", first.method());
        // getPath() is decoded, so %3A-encoded colons also match.
        assertEquals(expectedMetaPath("2026-10-20"), first.path());
        assertEquals(API_KEY, first.apiKey());
    }

    @Test
    void downloadsDatosUrlWithoutApiKey() {
        fetch("2026-10-20");

        assertEquals(2, requests.size());
        Request second = requests.get(1);
        assertEquals("GET", second.method());
        assertEquals(DATOS_PATH, second.path());
        assertNull(second.apiKey(), "the datos URL must be fetched without the API key");
    }

    @Test
    void returnsDatosBytesUnchanged() {
        byte[] expected = aemetBody("bytes-unchanged");
        datosBody = expected.clone();

        assertArrayEquals(expected, fetch("2026-10-20"));
    }

    @Test
    void returnsDatosBytesUnchangedWithLeadingWhitespace() {
        byte[] expected = ("\r\n  " + new String(aemetBody("ws"), StandardCharsets.ISO_8859_1))
                .getBytes(StandardCharsets.ISO_8859_1);
        datosBody = expected.clone();

        assertArrayEquals(expected, fetch("2026-10-20"));
    }

    @Test
    void acceptsEmptyJsonArrayAsDatos() {
        // "Is not a JSON array" fails; an array (even with no stations) is a valid AEMET answer.
        datosBody = "[ ]".getBytes(StandardCharsets.UTF_8);

        assertArrayEquals("[ ]".getBytes(StandardCharsets.UTF_8), fetch("2026-10-20"));
    }

    // Criterion 2: DST days still ask for the date's UTC range (not local bounds).

    @ParameterizedTest
    @ValueSource(strings = {"2026-03-29", "2026-10-25"})
    void dstDayRequestUsesTheDateUtcRange(String date) {
        fetch(date);

        assertEquals(expectedMetaPath(date), requests.get(0).path());
    }

    // Criterion 5: the API key is read only when AEMET is actually called.

    @Test
    void constructingTheClientDoesNotReadTheApiKey() {
        assertDoesNotThrow(() -> new AemetHttpClient(URI.create(origin() + BASE_PATH), Duration.ofSeconds(5), () -> {
            throw new IllegalStateException("API key must not be read at construction");
        }));
        assertEquals(0, apiKeyReads.get());
        assertTrue(requests.isEmpty());
    }

    @Test
    void defaultBaseUriIsAemetOpenData() {
        assertEquals(URI.create("https://opendata.aemet.es/opendata/api"), AemetHttpClient.DEFAULT_BASE_URI);
    }

    // Criterion 4: every failure mode -> SourceUnavailableException.

    @ParameterizedTest
    @ValueSource(ints = {400, 500, 503})
    void nonSuccessHttpStatusOnFirstCallFails(int code) {
        metaStatus = code;
        metaBody = "Internal error";

        SourceUnavailableException e = fetchFails();

        assertTrue(e.getMessage().contains(String.valueOf(code)), "message should name the status: " + e.getMessage());
        assertEquals(1, requests.size(), "datos must not be downloaded after a failed first call");
    }

    @Test
    void nonSuccessHttpStatusWithAemetBodyFailsWithDescripcion() {
        // AEMET answers "no data" as HTTP 404 with its JSON envelope.
        metaStatus = 404;
        metaBody = meta(404, "No hay datos que satisfagan esos criterios", null);

        SourceUnavailableException e = fetchFails();

        assertTrue(e.getMessage().contains("No hay datos que satisfagan esos criterios"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "401|API key invalido",
                "404|No hay datos que satisfagan esos criterios",
                "429|Limite de peticiones o caudal por minuto excedido para este usuario"
            })
    void estadoOtherThan200FailsWithDescripcion(String estadoAndDescripcion) {
        String[] parts = estadoAndDescripcion.split("\\|");
        metaStatus = 200;
        metaBody = meta(Integer.parseInt(parts[0]), parts[1], null);

        SourceUnavailableException e = fetchFails();

        assertTrue(e.getMessage().contains(parts[1]), "message should carry AEMET's descripcion: " + e.getMessage());
        assertEquals(1, requests.size(), "datos must not be downloaded when estado is not 200");
    }

    @Test
    void estadoOtherThan200FailsEvenWithDatosUrl() {
        metaBody = meta(404, "No hay datos que satisfagan esos criterios", datosUrl());

        SourceUnavailableException e = fetchFails();

        assertTrue(e.getMessage().contains("No hay datos que satisfagan esos criterios"), e.getMessage());
    }

    @Test
    void missingDatosUrlFails() {
        metaBody = meta(200, "exito", null);

        fetchFails();

        assertEquals(1, requests.size());
    }

    @Test
    void datosUrlOnAnotherHostFailsWithoutDownloadingIt() {
        // Same stub, reached through another host name: the client must refuse it before any download.
        metaBody = meta(200, "exito", "http://localhost:" + server.getAddress().getPort() + DATOS_PATH);

        SourceUnavailableException e = fetchFails();

        assertTrue(e.getMessage().contains("not on http://127.0.0.1"), e.getMessage());
        assertEquals(1, requests.size());
    }

    @Test
    void datosUrlWithAnotherSchemeFails() {
        metaBody = meta(200, "exito", "https://127.0.0.1:" + server.getAddress().getPort() + DATOS_PATH);

        fetchFails();

        assertEquals(1, requests.size());
    }

    @Test
    void redirectOnFirstCallFailsAndTheApiKeyIsNotSentElsewhere() {
        metaStatus = 302;
        metaBody = "";
        metaLocation = "http://localhost:" + server.getAddress().getPort() + "/elsewhere";

        SourceUnavailableException e = fetchFails();

        assertTrue(e.getMessage().contains("HTTP status 302"), e.getMessage());
        assertEquals(1, requests.size(), "the redirect must not be followed");
    }

    @Test
    void redirectOnDatosDownloadFailsWithoutFollowingIt() {
        datosStatus = 302;
        datosBody = new byte[0];
        datosLocation = "http://localhost:" + server.getAddress().getPort() + "/elsewhere";

        fetchFails();

        assertEquals(2, requests.size(), "the redirect must not be followed");
    }

    @Test
    void latin1FirstResponseWithoutCharsetIsRead() {
        metaRawBody = meta(200, "Éxito", datosUrl()).getBytes(StandardCharsets.ISO_8859_1);

        assertArrayEquals(datosBody, fetch("2026-10-20"));
    }

    @Test
    void latin1ErrorKeepsItsDescripcion() {
        metaRawBody = meta(404, "No hay datos que satisfagan esos criterios, revise la petición", null)
                .getBytes(StandardCharsets.ISO_8859_1);

        SourceUnavailableException e = fetchFails();

        assertTrue(e.getMessage().contains("revise la petición"), e.getMessage());
    }

    @Test
    void declaredUtf8CharsetIsUsed() {
        metaContentType = "application/json;charset=UTF-8";
        metaRawBody = meta(401, "Petición no autorizada", null).getBytes(StandardCharsets.UTF_8);

        SourceUnavailableException e = fetchFails();

        assertTrue(e.getMessage().contains("Petición no autorizada"), e.getMessage());
    }

    @Test
    void firstCallBodyThatIsNotJsonFails() {
        metaBody = "<html>maintenance</html>";

        fetchFails();
    }

    @Test
    void firstCallTimeoutFails() {
        metaDelayMillis = 3_000;
        long started = System.nanoTime();

        fetchFails(SHORT_TIMEOUT);

        long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
        assertTrue(elapsedMillis < 2_000, "should give up near the request timeout, took " + elapsedMillis + " ms");
    }

    @ParameterizedTest
    @ValueSource(ints = {404, 500, 503})
    void datosDownloadFailureFails(int code) {
        datosStatus = code;
        datosBody = "gone".getBytes(StandardCharsets.UTF_8);

        fetchFails();

        assertEquals(2, requests.size());
    }

    @Test
    void datosDownloadTimeoutFails() {
        datosDelayMillis = 3_000;
        long started = System.nanoTime();

        fetchFails(SHORT_TIMEOUT);

        long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
        assertTrue(elapsedMillis < 2_000, "should give up near the request timeout, took " + elapsedMillis + " ms");
    }

    @Test
    void emptyDatosFails() {
        datosBody = new byte[0];

        fetchFails();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"descripcion\":\"No hay datos\",\"estado\":404}",
                "<html><body>error</body></html>",
                "   ",
                "null"
            })
    void datosThatIsNotAJsonArrayFails(String body) {
        datosBody = body.getBytes(StandardCharsets.UTF_8);

        fetchFails();
    }
}
