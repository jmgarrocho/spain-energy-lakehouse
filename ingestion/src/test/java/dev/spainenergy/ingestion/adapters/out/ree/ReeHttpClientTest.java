package dev.spainenergy.ingestion.adapters.out.ree;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.ingestion.application.ReeDataset;
import dev.spainenergy.ingestion.ports.SourceUnavailableException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Runs against a local JDK HttpServer on 127.0.0.1; no internet. */
class ReeHttpClientTest {

    private static final String BASE_PATH = "/apidatos/es/datos";
    private static final Duration SHORT_TIMEOUT = Duration.ofMillis(300);

    private HttpServer server;
    private ExecutorService executor;
    private final CountDownLatch releaseSlowHandlers = new CountDownLatch(1);
    private final List<URI> requests = new CopyOnWriteArrayList<>();
    private final List<String> methods = new CopyOnWriteArrayList<>();

    private volatile int status = 200;
    private volatile byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
    private volatile long delayMillis = 0;
    private volatile boolean slowBody = false;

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

    private void handle(HttpExchange exchange) throws IOException {
        requests.add(exchange.getRequestURI());
        methods.add(exchange.getRequestMethod());
        try {
            if (delayMillis > 0) {
                releaseSlowHandlers.await(delayMillis, TimeUnit.MILLISECONDS);
            }
            if (slowBody) {
                // Headers right away, then one byte every 500 ms (chunked): the body takes ~3 s.
                exchange.sendResponseHeaders(status, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    for (int i = 0; i < 6 && releaseSlowHandlers.getCount() > 0; i++) {
                        out.write('x');
                        out.flush();
                        releaseSlowHandlers.await(500, TimeUnit.MILLISECONDS);
                    }
                }
                return;
            }
            byte[] payload = body;
            exchange.sendResponseHeaders(status, payload.length == 0 ? -1 : payload.length);
            if (payload.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payload);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // client gave up (timeout test)
        } finally {
            exchange.close();
        }
    }

    private ReeHttpClient client(Duration timeout) {
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + BASE_PATH);
        return new ReeHttpClient(base, timeout);
    }

    private ReeHttpClient client() {
        return client(Duration.ofSeconds(5));
    }

    private static Map<String, String> queryParams(URI uri) {
        Map<String, String> params = new LinkedHashMap<>();
        String raw = uri.getRawQuery();
        if (raw == null) {
            return params;
        }
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            params.put(
                    URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                    kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
        return params;
    }

    private static void assertNamesDatasetAndDate(String message, String date) {
        ReeDataset dataset = ReeDataset.DEMAND_REAL_TIME;
        assertTrue(
                message.contains(dataset.slug())
                        || message.contains(dataset.path())
                        || message.contains(dataset.name()),
                "message should name the dataset: " + message);
        assertTrue(message.contains(date), "message should name the date: " + message);
    }

    // Criterion 1: request path and local-day query.

    @Test
    void requestsDemandRealTimeForLocalDay() {
        body = "{\"data\":1}".getBytes(StandardCharsets.UTF_8);

        client().fetch(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27"));

        assertEquals(1, requests.size());
        assertEquals("GET", methods.get(0));
        URI uri = requests.get(0);
        assertEquals(BASE_PATH + "/demanda/demanda-tiempo-real", uri.getPath());
        Map<String, String> params = queryParams(uri);
        assertEquals("2026-11-27T00:00", params.get("start_date"));
        assertEquals("2026-11-27T23:59", params.get("end_date"));
        assertEquals("hour", params.get("time_trunc"));
    }

    @Test
    void returnsResponseBytesUnchanged() {
        byte[] expected = ("{ \"included\" : [ {\"title\":\"Demanda en tiempo real · energía\"} ] }\n\n")
                .getBytes(StandardCharsets.UTF_8);
        body = expected.clone();

        byte[] actual = client().fetch(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27"))
                .body();

        assertArrayEquals(expected, actual);
    }

    // Criterion 6: DST days still use local T00:00-T23:59.

    @ParameterizedTest
    @ValueSource(strings = {"2026-03-29", "2026-10-25"})
    void dstDayRequestStillUsesLocalMidnightToEndOfDay(String date) {
        client().fetch(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse(date));

        Map<String, String> params = queryParams(requests.get(0));
        assertEquals(date + "T00:00", params.get("start_date"));
        assertEquals(date + "T23:59", params.get("end_date"));
    }

    // Criterion 4: non-2xx, empty body, timeout.

    @ParameterizedTest
    @ValueSource(ints = {400, 404, 429, 500, 503})
    void nonSuccessStatusFailsNamingDatasetDateAndStatus(int code) {
        status = code;
        body = "{\"errors\":[{\"detail\":\"boom\"}]}".getBytes(StandardCharsets.UTF_8);

        SourceUnavailableException e = assertThrows(
                SourceUnavailableException.class,
                () -> client().fetch(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27")));

        assertNamesDatasetAndDate(e.getMessage(), "2026-11-27");
        assertTrue(e.getMessage().contains(String.valueOf(code)), "message should name the status: " + e.getMessage());
    }

    @Test
    void emptyBodyFailsNamingDatasetDateAndStatus() {
        status = 200;
        body = new byte[0];

        SourceUnavailableException e = assertThrows(
                SourceUnavailableException.class,
                () -> client().fetch(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27")));

        assertNamesDatasetAndDate(e.getMessage(), "2026-11-27");
        assertTrue(e.getMessage().contains("200"), "message should name the status: " + e.getMessage());
    }

    @Test
    void timeoutFailsNamingDatasetDateAndTimeout() {
        delayMillis = 3_000;
        long started = System.nanoTime();

        SourceUnavailableException e = assertThrows(
                SourceUnavailableException.class,
                () -> client(SHORT_TIMEOUT).fetch(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27")));

        long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
        assertTrue(elapsedMillis < 2_000, "should give up near the request timeout, took " + elapsedMillis + " ms");
        assertNamesDatasetAndDate(e.getMessage(), "2026-11-27");
        assertTrue(e.getMessage().toLowerCase().contains("timeout"), "message should say timeout: " + e.getMessage());
    }

    @Test
    void slowBodyAfterHeadersStillTimesOut() {
        // HttpRequest.timeout only covers the wait for the headers; the client must enforce a deadline on the body.
        slowBody = true;
        long started = System.nanoTime();

        SourceUnavailableException e = assertThrows(
                SourceUnavailableException.class,
                () -> client(SHORT_TIMEOUT).fetch(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27")));

        long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();
        assertTrue(elapsedMillis < 2_000, "should give up near the request timeout, took " + elapsedMillis + " ms");
        assertNamesDatasetAndDate(e.getMessage(), "2026-11-27");
        assertTrue(e.getMessage().toLowerCase().contains("timeout"), "message should say timeout: " + e.getMessage());
    }

    @Test
    void doesNotAlterBinaryLikeBytes() {
        byte[] expected = new byte[256];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = (byte) i;
        }
        body = Arrays.copyOf(expected, expected.length);

        assertArrayEquals(
                expected,
                client().fetch(ReeDataset.DEMAND_REAL_TIME, SpanishDay.parse("2026-11-27"))
                        .body());
    }
}
