package dev.spainenergy.ingestion.adapters.in;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * End to end against LocalStack S3 and a local REE stub: the shaded Lambda jar runs in a child JVM, wired only
 * through {@code new IngestionHandler()} and environment variables, as in AWS. Skipped (not failed) without Docker.
 */
@Testcontainers(disabledWithoutDocker = true)
class IngestionHandlerLocalStackIT {

    private static final String DATE = "2026-11-27";
    private static final String REE_PATH_PREFIX = "/apidatos/es/datos";
    private static final String REE_DEMAND_PATH = REE_PATH_PREFIX + "/demanda/demanda-tiempo-real";
    private static final long CHILD_TIMEOUT_SECONDS = 90;
    private static final AtomicInteger BUCKET_SEQ = new AtomicInteger();

    @Container
    static final LocalStackContainer LOCALSTACK =
            new LocalStackContainer(localStackImage(System.getProperty("localstack.image")));

    /**
     * The image from {@code -Dlocalstack.image} (default {@code localstack/localstack:4.12}), declared a compatible
     * substitute so a LocalStack-compatible emulator such as Floci ({@code floci/floci:2.6.0}, #38) is accepted.
     */
    static DockerImageName localStackImage(String configured) {
        String image = configured == null || configured.isBlank() ? "localstack/localstack:4.12" : configured;
        return DockerImageName.parse(image).asCompatibleSubstituteFor("localstack/localstack");
    }

    private static Path shadedJar;
    private static URI s3Endpoint;
    private static S3Client s3;

    private HttpServer reeStub;
    private final List<URI> reeRequests = new CopyOnWriteArrayList<>();
    private final ConcurrentLinkedQueue<StubResponse> reeResponses = new ConcurrentLinkedQueue<>();
    private String bucket;

    @TempDir
    Path tempDir;

    private record StubResponse(int status, byte[] body) {}

    private record ChildRun(int exitCode, List<String> stdout, String allOutput) {

        Optional<String> value(String name) {
            return stdout.stream()
                    .filter(l -> l.startsWith(name + "="))
                    .map(l -> l.substring(name.length() + 1))
                    .findFirst();
        }

        List<String> values(String name) {
            return stdout.stream()
                    .filter(l -> l.startsWith(name + "="))
                    .map(l -> l.substring(name.length() + 1))
                    .collect(Collectors.toList());
        }
    }

    @BeforeAll
    static void setUpAll() throws IOException {
        shadedJar = findShadedJar();
        s3Endpoint = ipEndpoint(LOCALSTACK.getEndpoint());
        s3 = S3Client.builder()
                .endpointOverride(s3Endpoint)
                .forcePathStyle(true)
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .httpClient(UrlConnectionHttpClient.create())
                .build();
    }

    @BeforeEach
    void setUp() throws IOException {
        bucket = "bronze-it-" + BUCKET_SEQ.incrementAndGet() + "-" + System.nanoTime();
        s3.createBucket(b -> b.bucket(bucket));
        assertTrue(objectKeys().isEmpty(), "bucket must start empty");

        reeStub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        reeStub.createContext("/", exchange -> {
            reeRequests.add(exchange.getRequestURI());
            StubResponse response = reeResponses.poll();
            if (response == null) {
                response = new StubResponse(
                        500, "{\"error\":\"no stub response queued\"}".getBytes(StandardCharsets.UTF_8));
            }
            byte[] payload = response.body();
            exchange.sendResponseHeaders(response.status(), payload.length == 0 ? -1 : payload.length);
            if (payload.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payload);
                }
            }
            exchange.close();
        });
        reeStub.start();
    }

    @AfterEach
    void tearDown() {
        reeStub.stop(0);
    }

    // Criterion 2

    @Test
    void savesFixtureBytesUnchangedUnderBronzeKeyAndReturnsKey() throws Exception {
        byte[] fixture = fixture(DATE);
        reeResponses.add(new StubResponse(200, fixture));

        ChildRun run = runHandler(DATE, baseEnv());

        assertEquals(0, run.exitCode(), run.allOutput());
        String key = bronzeKey(DATE);
        assertEquals(List.of(key), run.values("RESULT_KEY"), run.allOutput());
        assertEquals(Optional.of(DATE), run.value("RESULT_DATE"), run.allOutput());
        assertEquals(List.of(key), objectKeys());
        assertArrayEquals(fixture, objectBytes(key));
    }

    @Test
    void noArgWiringCallsReeAtReeBaseUrlForTheLocalDay() throws Exception {
        reeResponses.add(new StubResponse(200, fixture(DATE)));

        ChildRun run = runHandler(DATE, baseEnv());

        assertEquals(0, run.exitCode(), run.allOutput());
        assertEquals(1, reeRequests.size(), "the handler must call the REE stub, not the real API");
        URI request = reeRequests.get(0);
        assertEquals(REE_DEMAND_PATH, request.getPath());
        assertTrue(request.getQuery().contains("start_date=" + DATE + "T00:00"), request.getQuery());
        assertTrue(request.getQuery().contains("end_date=" + DATE + "T23:59"), request.getQuery());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-03-29", "2026-10-25"})
    void dstDayIsStoredUnderItsLocalDateKeyWithBytesUnchanged(String date) throws Exception {
        // 23-hour (March) and 25-hour (October) days: still one object under the Spanish calendar date.
        byte[] fixture = fixture(date);
        reeResponses.add(new StubResponse(200, fixture));

        ChildRun run = runHandler(date, baseEnv());

        assertEquals(0, run.exitCode(), run.allOutput());
        assertEquals(List.of(bronzeKey(date)), run.values("RESULT_KEY"), run.allOutput());
        assertEquals(List.of(bronzeKey(date)), objectKeys());
        assertArrayEquals(fixture, objectBytes(bronzeKey(date)));
        URI request = reeRequests.get(0);
        assertTrue(request.getQuery().contains("start_date=" + date + "T00:00"), request.getQuery());
        assertTrue(request.getQuery().contains("end_date=" + date + "T23:59"), request.getQuery());
    }

    // Criterion 3

    @Test
    void sameDayIngestedTwiceKeepsOneObjectWithSecondBody() throws Exception {
        byte[] first = fixture(DATE);
        byte[] second = ("{\"rerun\":true,\"nota\":\"segunda respuesta · energía\"}").getBytes(StandardCharsets.UTF_8);
        reeResponses.add(new StubResponse(200, first));
        reeResponses.add(new StubResponse(200, second));

        ChildRun firstRun = runHandler(DATE, baseEnv());
        ChildRun secondRun = runHandler(DATE, baseEnv());

        assertEquals(0, firstRun.exitCode(), firstRun.allOutput());
        assertEquals(0, secondRun.exitCode(), secondRun.allOutput());
        assertEquals(firstRun.values("RESULT_KEY"), secondRun.values("RESULT_KEY"), "re-run must reuse the key");
        assertEquals(List.of(bronzeKey(DATE)), objectKeys());
        assertArrayEquals(second, objectBytes(bronzeKey(DATE)));
    }

    @Test
    void sameDayIngestedTwiceWithSameBodyStillHoldsOneObject() throws Exception {
        byte[] fixture = fixture(DATE);
        reeResponses.add(new StubResponse(200, fixture));
        reeResponses.add(new StubResponse(200, fixture));

        assertEquals(0, runHandler(DATE, baseEnv()).exitCode());
        assertEquals(0, runHandler(DATE, baseEnv()).exitCode());

        assertEquals(List.of(bronzeKey(DATE)), objectKeys());
        assertArrayEquals(fixture, objectBytes(bronzeKey(DATE)));
    }

    // Criterion 4

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    void missingOrBlankBucketNameFailsInitWithIllegalStateExceptionAndWritesNothing(String bucketName)
            throws Exception {
        reeResponses.add(new StubResponse(200, fixture(DATE)));
        Map<String, String> env = baseEnv();
        if (bucketName == null) {
            env.remove("BUCKET_NAME");
        } else {
            env.put("BUCKET_NAME", bucketName);
        }

        ChildRun run = runHandler(DATE, env);

        assertNotEquals(0, run.exitCode(), run.allOutput());
        assertEquals(Optional.of("init"), run.value("ERROR_PHASE"), run.allOutput());
        assertEquals(Optional.of(IllegalStateException.class.getName()), run.value("ERROR_CLASS"), run.allOutput());
        assertTrue(run.value("ERROR_MESSAGE").orElse("").contains("BUCKET_NAME"), run.allOutput());
        assertTrue(reeRequests.isEmpty(), "REE must not be called when the Lambda cannot initialise");
        assertTrue(objectKeys().isEmpty(), "nothing may be written to the bucket");
    }

    // Criterion 5

    @Test
    void reeServerErrorFailsInvocationAndLeavesBucketUnchanged() throws Exception {
        reeResponses.add(
                new StubResponse(500, "{\"errors\":[{\"detail\":\"boom\"}]}".getBytes(StandardCharsets.UTF_8)));

        ChildRun run = runHandler(DATE, baseEnv());

        assertNotEquals(0, run.exitCode(), run.allOutput());
        assertEquals(Optional.of("invoke"), run.value("ERROR_PHASE"), run.allOutput());
        // Step Functions retries on this top-level error name (contract from #9).
        assertEquals(
                Optional.of("dev.spainenergy.ingestion.ports.SourceUnavailableException"),
                run.value("ERROR_CLASS"),
                run.allOutput());
        assertTrue(run.value("ERROR_MESSAGE").orElse("").contains("500"), run.allOutput());
        assertEquals(1, reeRequests.size());
        assertTrue(objectKeys().isEmpty(), "a failed invocation must not write anything");
    }

    @Test
    void reeServerErrorOnReRunKeepsPreviouslyIngestedObject() throws Exception {
        byte[] fixture = fixture(DATE);
        reeResponses.add(new StubResponse(200, fixture));
        reeResponses.add(new StubResponse(500, "{}".getBytes(StandardCharsets.UTF_8)));

        assertEquals(0, runHandler(DATE, baseEnv()).exitCode());
        ChildRun failed = runHandler(DATE, baseEnv());

        assertNotEquals(0, failed.exitCode(), failed.allOutput());
        assertEquals(List.of(bronzeKey(DATE)), objectKeys());
        assertArrayEquals(fixture, objectBytes(bronzeKey(DATE)), "the failed re-run must not touch the old object");
    }

    @Test
    void emptyReeResponseFailsInvocationAndLeavesBucketUnchanged() throws Exception {
        reeResponses.add(new StubResponse(200, new byte[0]));

        ChildRun run = runHandler(DATE, baseEnv());

        assertNotEquals(0, run.exitCode(), run.allOutput());
        assertEquals(Optional.of("invoke"), run.value("ERROR_PHASE"), run.allOutput());
        assertTrue(objectKeys().isEmpty(), "an empty response must not become a bronze object");
    }

    // Helpers

    private static String bronzeKey(String date) {
        return "bronze/ree/demand-real-time/date=" + date + "/demand-real-time.json";
    }

    private static byte[] fixture(String date) throws IOException {
        String resource = "/fixtures/ree/demand-real-time-" + date + ".json";
        try (InputStream in = IngestionHandlerLocalStackIT.class.getResourceAsStream(resource)) {
            assertNotNull(in, "missing fixture " + resource);
            byte[] bytes = in.readAllBytes();
            assertTrue(bytes.length > 0, "empty fixture " + resource);
            return bytes;
        }
    }

    private List<String> objectKeys() {
        return s3.listObjectsV2(b -> b.bucket(bucket)).contents().stream()
                .map(S3Object::key)
                .sorted()
                .collect(Collectors.toList());
    }

    private byte[] objectBytes(String key) {
        return s3.getObjectAsBytes(b -> b.bucket(bucket).key(key)).asByteArray();
    }

    /** Environment of a cold Lambda: only what the function needs; nothing inherited from the developer's AWS setup. */
    private Map<String, String> baseEnv() {
        Map<String, String> env = new java.util.HashMap<>();
        env.put("BUCKET_NAME", bucket);
        env.put("AWS_REGION", LOCALSTACK.getRegion());
        env.put("AWS_ACCESS_KEY_ID", LOCALSTACK.getAccessKey());
        env.put("AWS_SECRET_ACCESS_KEY", LOCALSTACK.getSecretKey());
        env.put("AWS_ENDPOINT_URL_S3", s3Endpoint.toString());
        env.put("REE_BASE_URL", "http://127.0.0.1:" + reeStub.getAddress().getPort() + REE_PATH_PREFIX);
        // Never pick up real profiles or instance metadata.
        env.put("AWS_CONFIG_FILE", tempDir.resolve("no-aws-config").toString());
        env.put(
                "AWS_SHARED_CREDENTIALS_FILE",
                tempDir.resolve("no-aws-credentials").toString());
        env.put("AWS_EC2_METADATA_DISABLED", "true");
        return env;
    }

    private ChildRun runHandler(String date, Map<String, String> env) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = shadedJar.toAbsolutePath() + File.pathSeparator + runnerClasspath();
        List<String> command = new ArrayList<>(List.of(java, "-cp", classpath, HandlerProcessMain.class.getName()));
        if (date != null) {
            command.add(date);
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        Map<String, String> childEnv = builder.environment();
        childEnv.keySet().removeIf(k -> k.startsWith("AWS_") || k.equals("BUCKET_NAME") || k.equals("REE_BASE_URL"));
        childEnv.putAll(env);
        Path stdout = Files.createTempFile(tempDir, "child-", ".out");
        Path stderr = Files.createTempFile(tempDir, "child-", ".err");
        builder.redirectOutput(stdout.toFile());
        builder.redirectError(stderr.toFile());

        Process process = builder.start();
        if (!process.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("child JVM did not finish in " + CHILD_TIMEOUT_SECONDS + " s: "
                    + Files.readString(stdout) + Files.readString(stderr));
        }
        List<String> lines = Files.readAllLines(stdout, StandardCharsets.UTF_8);
        String all = "exit=" + process.exitValue() + "\n--- stdout ---\n" + String.join("\n", lines)
                + "\n--- stderr ---\n" + Files.readString(stderr, StandardCharsets.UTF_8);
        return new ChildRun(process.exitValue(), lines, all);
    }

    /** Directory holding HandlerProcessMain (target/test-classes); the handler itself comes from the shaded jar. */
    private static String runnerClasspath() {
        try {
            return Path.of(HandlerProcessMain.class
                            .getProtectionDomain()
                            .getCodeSource()
                            .getLocation()
                            .toURI())
                    .toString();
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path findShadedJar() throws IOException {
        Path target = Path.of("target");
        String version = System.getProperty("project.version");
        if (version != null && !version.isBlank()) {
            Path jar = target.resolve("ingestion-" + version + ".jar");
            assertTrue(Files.isRegularFile(jar), "shaded jar not found at " + jar.toAbsolutePath() + "; run package");
            return jar;
        }
        try (DirectoryStream<Path> jars = Files.newDirectoryStream(target, "ingestion-*.jar")) {
            for (Path jar : jars) {
                return jar;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list " + target.toAbsolutePath(), e);
        }
        throw new AssertionError("shaded jar ingestion-<version>.jar not found in " + target.toAbsolutePath());
    }

    /**
     * The SDK uses path-style requests when the endpoint host is an IP address; a host name such as
     * {@code localhost} would turn into {@code <bucket>.localhost} (virtual-hosted style) and fail to resolve.
     */
    private static URI ipEndpoint(URI endpoint) throws IOException {
        String host = endpoint.getHost();
        String ip = "localhost".equalsIgnoreCase(host)
                ? "127.0.0.1"
                : InetAddress.getByName(host).getHostAddress();
        try {
            return new URI(endpoint.getScheme(), null, ip, endpoint.getPort(), null, null, null);
        } catch (URISyntaxException e) {
            throw new IOException(e);
        }
    }
}
