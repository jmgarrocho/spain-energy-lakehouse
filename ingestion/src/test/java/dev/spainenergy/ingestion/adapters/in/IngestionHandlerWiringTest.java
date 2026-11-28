package dev.spainenergy.ingestion.adapters.in;

import static dev.spainenergy.ingestion.testing.Fixtures.DEMAND_KEY_2026_11_27;
import static dev.spainenergy.ingestion.testing.Fixtures.JUST_AFTER_MADRID_MIDNIGHT;
import static dev.spainenergy.ingestion.testing.Fixtures.reeBody;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.spainenergy.ingestion.adapters.out.ree.ReeHttpClient;
import dev.spainenergy.ingestion.adapters.out.s3.FakeS3Client;
import dev.spainenergy.ingestion.adapters.out.s3.S3RawStore;
import dev.spainenergy.ingestion.application.IngestReeDay;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Handler + real REE HTTP adapter (local JDK server) + real S3 adapter (fake S3Client). No network. */
class IngestionHandlerWiringTest {

    private static final String BUCKET = "test-lakehouse-bucket";

    private HttpServer server;
    private final List<URI> requests = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    private volatile byte[] body = reeBody("wired");

    private final FakeS3Client s3 = new FakeS3Client();
    private IngestionHandler handler;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI());
            byte[] payload = body;
            exchange.sendResponseHeaders(status, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/apidatos/es/datos");
        handler = new IngestionHandler(new IngestReeDay(
                new ReeHttpClient(base, Duration.ofSeconds(5)),
                new S3RawStore(s3, BUCKET),
                JUST_AFTER_MADRID_MIDNIGHT));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void requestsReeDemandAndWritesBytesUnchangedToBronzeKey() {
        byte[] expected = body.clone();

        Map<String, Object> result = handler.handleRequest(Map.of("date", "2026-11-27"), null);

        assertEquals(1, requests.size());
        URI uri = requests.get(0);
        assertEquals("/apidatos/es/datos/demanda/demanda-tiempo-real", uri.getPath());
        String query = uri.getQuery();
        assertTrue(query.contains("start_date=2026-11-27T00:00"), query);
        assertTrue(query.contains("end_date=2026-11-27T23:59"), query);
        assertEquals(List.of(DEMAND_KEY_2026_11_27), result.get("keys"));
        assertEquals(1, s3.objects().size());
        assertArrayEquals(expected, s3.objects().get(BUCKET + "/" + DEMAND_KEY_2026_11_27));
    }

    @Test
    void reeErrorFailsInvocationAndWritesNothingToS3() {
        status = 500;

        assertThrows(RuntimeException.class, () -> handler.handleRequest(Map.of("date", "2026-11-27"), null));

        assertTrue(s3.putRequests().isEmpty());
    }
}
