package dev.spainenergy.ingestion.adapters.in;

import static dev.spainenergy.ingestion.testing.Fixtures.AEMET_KEY_2026_10_20;
import static dev.spainenergy.ingestion.testing.Fixtures.JUST_AFTER_MADRID_MIDNIGHT;
import static dev.spainenergy.ingestion.testing.Fixtures.aemetBody;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.spainenergy.ingestion.adapters.out.aemet.AemetHttpClient;
import dev.spainenergy.ingestion.adapters.out.ree.ReeHttpClient;
import dev.spainenergy.ingestion.adapters.out.s3.FakeS3Client;
import dev.spainenergy.ingestion.adapters.out.s3.S3RawStore;
import dev.spainenergy.ingestion.adapters.out.ssm.FakeSsmClient;
import dev.spainenergy.ingestion.adapters.out.ssm.SsmParameterApiKey;
import dev.spainenergy.ingestion.application.IngestAemetDay;
import dev.spainenergy.ingestion.application.IngestReeDay;
import dev.spainenergy.ingestion.ports.SourceUnavailableException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Story #4: handler + real AEMET HTTP adapter (local JDK server for both steps) + real SSM key reader (fake
 * SsmClient) + real S3 adapter (fake S3Client). No network.
 */
class IngestionHandlerAemetWiringTest {

    private static final String BUCKET = "test-lakehouse-bucket";
    private static final String PARAMETER = "/spain-energy/aemet/api-key";
    private static final String API_KEY = "wired-api-key";
    private static final String DATOS_PATH = "/opendata/sh/wired";

    private record Request(String path, String apiKey) {}

    private HttpServer server;
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private volatile int metaStatus = 200;
    private volatile String metaBody; // null -> success pointing to DATOS_PATH
    private volatile byte[] datosBody = aemetBody("wired");

    private final FakeS3Client s3 = new FakeS3Client();
    private final FakeSsmClient ssm = new FakeSsmClient().withSecureString(PARAMETER, API_KEY);
    private IngestionHandler handler;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.add(new Request(path, exchange.getRequestHeaders().getFirst("api_key")));
            int status;
            byte[] payload;
            if (path.equals(DATOS_PATH)) {
                status = 200;
                payload = datosBody;
            } else {
                status = metaStatus;
                String body = metaBody != null
                        ? metaBody
                        : "{\"descripcion\":\"exito\",\"estado\":200,\"datos\":\"" + origin() + DATOS_PATH + "\"}";
                payload = body.getBytes(StandardCharsets.UTF_8);
            }
            exchange.sendResponseHeaders(status, payload.length == 0 ? -1 : payload.length);
            if (payload.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payload);
                }
            }
            exchange.close();
        });
        server.start();
        S3RawStore store = new S3RawStore(s3, BUCKET);
        URI aemetBase = URI.create(origin() + "/opendata/api");
        handler = new IngestionHandler(
                new IngestReeDay(
                        new ReeHttpClient(URI.create(origin() + "/apidatos/es/datos"), Duration.ofSeconds(5)),
                        store,
                        JUST_AFTER_MADRID_MIDNIGHT),
                () -> new IngestAemetDay(
                        new AemetHttpClient(aemetBase, Duration.ofSeconds(5), new SsmParameterApiKey(ssm, PARAMETER)),
                        store,
                        JUST_AFTER_MADRID_MIDNIGHT));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private String origin() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    // Criterion 1

    @Test
    void aemetEventDownloadsDatosAndWritesBytesUnchangedToBronzeKey() {
        byte[] expected = datosBody.clone();

        Map<String, Object> result = handler.handleRequest(Map.of("source", "aemet", "date", "2026-10-20"), null);

        assertEquals(Map.of("source", "aemet", "date", "2026-10-20", "keys", List.of(AEMET_KEY_2026_10_20)), result);
        assertEquals(2, requests.size());
        assertEquals(
                "/opendata/api/valores/climatologicos/diarios/datos/fechaini/2026-10-20T00:00:00UTC"
                        + "/fechafin/2026-10-20T23:59:59UTC/todasestaciones",
                requests.get(0).path());
        assertEquals(API_KEY, requests.get(0).apiKey());
        assertEquals(DATOS_PATH, requests.get(1).path());
        assertEquals(null, requests.get(1).apiKey());
        assertEquals(1, s3.objects().size());
        assertArrayEquals(expected, s3.objects().get(BUCKET + "/" + AEMET_KEY_2026_10_20));
    }

    // Criterion 2

    @Test
    void sameAemetEventTwiceLeavesOneObject() {
        handler.handleRequest(Map.of("source", "aemet", "date", "2026-10-20"), null);
        byte[] latest = aemetBody("second-run");
        datosBody = latest;
        handler.handleRequest(Map.of("source", "aemet", "date", "2026-10-20"), null);

        assertEquals(1, s3.objects().size());
        assertArrayEquals(latest, s3.objects().get(BUCKET + "/" + AEMET_KEY_2026_10_20));
    }

    // Criterion 4

    @Test
    void aemetEstadoErrorFailsInvocationAndWritesNothingToS3() {
        metaBody = "{\"descripcion\":\"No hay datos que satisfagan esos criterios\",\"estado\":404}";

        SourceUnavailableException e = assertThrows(
                SourceUnavailableException.class,
                () -> handler.handleRequest(Map.of("source", "aemet", "date", "2026-10-20"), null));

        assertTrue(e.getMessage().contains("No hay datos que satisfagan esos criterios"), e.getMessage());
        assertTrue(s3.putRequests().isEmpty());
    }

    @Test
    void datosNotAJsonArrayFailsInvocationAndWritesNothingToS3() {
        datosBody = "<html>error</html>".getBytes(StandardCharsets.UTF_8);

        assertThrows(
                SourceUnavailableException.class,
                () -> handler.handleRequest(Map.of("source", "aemet", "date", "2026-10-20"), null));

        assertTrue(s3.putRequests().isEmpty());
    }

    // Criterion 5: the SSM key is read only for AEMET events, once per container.

    @Test
    void reeEventDoesNotReadTheAemetKey() {
        // The REE stub path is not served as REE here; whether it succeeds is irrelevant, SSM must stay untouched.
        try {
            handler.handleRequest(Map.of("date", "2026-11-27"), null);
        } catch (RuntimeException ignored) {
            // the shared stub answers REE with AEMET metadata
        }

        assertTrue(ssm.getParameterRequests().isEmpty());
    }

    @Test
    void aemetKeyIsReadOnceAcrossInvocations() {
        handler.handleRequest(Map.of("source", "aemet", "date", "2026-10-20"), null);
        handler.handleRequest(Map.of("source", "aemet", "date", "2026-10-19"), null);

        assertEquals(1, ssm.getParameterRequests().size());
    }

    @Test
    void tooRecentAemetDateFailsBeforeSsmHttpOrS3() {
        assertThrows(
                IllegalArgumentException.class,
                () -> handler.handleRequest(Map.of("source", "aemet", "date", "2026-11-25"), null));

        assertTrue(requests.isEmpty());
        assertTrue(ssm.getParameterRequests().isEmpty());
        assertTrue(s3.putRequests().isEmpty());
    }
}
