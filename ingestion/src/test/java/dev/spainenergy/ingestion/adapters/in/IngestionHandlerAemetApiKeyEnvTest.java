package dev.spainenergy.ingestion.adapters.in;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Story #4, criterion 5, through the real no-arg constructor and environment variables. The handler runs in a
 * child JVM (test classpath, no shaded jar, no Docker) so the environment can be controlled without mutating this
 * JVM's. AWS endpoints point to a closed local port, so nothing leaves the machine.
 */
class IngestionHandlerAemetApiKeyEnvTest {

    private static final long CHILD_TIMEOUT_SECONDS = 60;

    @TempDir
    Path tempDir;

    private HttpServer stub;
    private final List<URI> stubRequests = new CopyOnWriteArrayList<>();

    private record ChildRun(int exitCode, List<String> stdout, String allOutput) {

        Optional<String> value(String name) {
            return stdout.stream()
                    .filter(l -> l.startsWith(name + "="))
                    .map(l -> l.substring(name.length() + 1))
                    .findFirst();
        }
    }

    @BeforeEach
    void startStub() throws IOException {
        // Answers REE and AEMET alike with 503: enough to prove which source the invocation reached.
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", exchange -> {
            stubRequests.add(exchange.getRequestURI());
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        stub.start();
    }

    @AfterEach
    void stopStub() {
        stub.stop(0);
    }

    private String stubBase(String path) {
        return "http://127.0.0.1:" + stub.getAddress().getPort() + path;
    }

    @Test
    void missingAemetApiKeyParameterFailsTheAemetInvocationNotTheConstructor() throws Exception {
        ChildRun run = runHandler("2026-10-20", "aemet");

        assertEquals(3, run.exitCode(), run.allOutput());
        assertEquals(Optional.of("invoke"), run.value("ERROR_PHASE"), run.allOutput());
        assertTrue(
                run.value("ERROR_MESSAGE").orElse("").contains("AEMET_API_KEY_PARAMETER"),
                "the failure should name the missing variable: " + run.allOutput());
        assertTrue(stubRequests.isEmpty(), "AEMET must not be called without its key: " + stubRequests);
    }

    @Test
    void reeRunDoesNotNeedAemetApiKeyParameter() throws Exception {
        // No source: REE. The REE stub answers 503, so the run fails, but on REE, not on the AEMET variable.
        ChildRun run = runHandler("2026-11-27", null);

        assertEquals(3, run.exitCode(), run.allOutput());
        assertEquals(Optional.of("invoke"), run.value("ERROR_PHASE"), run.allOutput());
        assertEquals(
                Optional.of("dev.spainenergy.ingestion.ports.SourceUnavailableException"),
                run.value("ERROR_CLASS"),
                run.allOutput());
        assertFalse(run.allOutput().contains("AEMET_API_KEY_PARAMETER"), run.allOutput());
        assertEquals(1, stubRequests.size(), "REE must have been called");
        assertTrue(stubRequests.get(0).getPath().startsWith("/apidatos/es/datos"), stubRequests.toString());
    }

    private ChildRun runHandler(String date, String source) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> command = new ArrayList<>(
                List.of(java, "-cp", System.getProperty("java.class.path"), HandlerProcessMain.class.getName(), date));
        if (source != null) {
            command.add(source);
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        Map<String, String> env = builder.environment();
        env.keySet()
                .removeIf(k -> k.startsWith("AWS_")
                        || k.startsWith("AEMET_")
                        || k.equals("BUCKET_NAME")
                        || k.equals("REE_BASE_URL"));
        env.put("BUCKET_NAME", "env-test-bucket");
        env.put("REE_BASE_URL", stubBase("/apidatos/es/datos"));
        env.put("AEMET_BASE_URL", stubBase("/opendata/api"));
        env.put("AWS_REGION", "eu-south-2");
        env.put("AWS_ACCESS_KEY_ID", "test");
        env.put("AWS_SECRET_ACCESS_KEY", "test");
        env.put("AWS_ENDPOINT_URL", "http://127.0.0.1:9");
        env.put("AWS_ENDPOINT_URL_S3", "http://127.0.0.1:9");
        env.put("AWS_ENDPOINT_URL_SSM", "http://127.0.0.1:9");
        env.put("AWS_CONFIG_FILE", tempDir.resolve("no-aws-config").toString());
        env.put(
                "AWS_SHARED_CREDENTIALS_FILE",
                tempDir.resolve("no-aws-credentials").toString());
        env.put("AWS_EC2_METADATA_DISABLED", "true");
        builder.redirectErrorStream(true);

        Process process = builder.start();
        byte[] output;
        try (InputStream in = process.getInputStream()) {
            output = in.readAllBytes();
        }
        if (!process.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("child JVM did not finish in " + CHILD_TIMEOUT_SECONDS + " s");
        }
        String all = new String(output, StandardCharsets.UTF_8);
        return new ChildRun(process.exitValue(), all.lines().toList(), all);
    }
}
