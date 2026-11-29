package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.insightsFunctionId;
import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.render;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #26, criterion 1: the insights Lambda in the {@code Lakehouse} stack is Java 21 on ARM64, outside any VPC,
 * 3 min timeout, no async retries, its own 7-day log group, and {@code BUCKET_NAME}, {@code ATHENA_WORKGROUP} and
 * {@code BEDROCK_MODEL_ID} (an EU Claude Haiku inference profile by default, overridable with
 * {@code -c bedrockModelId=...}).
 */
class InsightsLambdaTest {

    private static final String DEFAULT_MODEL = "eu.anthropic.claude-haiku-4-5-20251001-v1:0";

    @TempDir
    static Path tempDir;

    private static Template template;
    private static String fnId;
    private static Map<String, Object> fn;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
        fnId = insightsFunctionId(template);
        fn = function(template, fnId);
    }

    private static Map<String, Object> function(Template t, String id) {
        return props(t.findResources("AWS::Lambda::Function").get(id));
    }

    private static Map<?, ?> environment(Map<String, Object> function) {
        Map<?, ?> env = (Map<?, ?>) function.get("Environment");
        assertNotNull(env, "the insights Lambda needs an Environment");
        return (Map<?, ?>) env.get("Variables");
    }

    private static Template synthWithContext(Map<String, Object> extra, String dirName) throws IOException {
        Map<String, Object> context = new HashMap<>(Map.of("alertEmail", InfraFixtures.ALERT_EMAIL));
        context.putAll(extra);
        Path dir = Files.createDirectories(tempDir.resolve(dirName));
        return Template.fromStack(
                InfraFixtures.synth(InfraFixtures.appWithContext(context), dir).lakehouse());
    }

    /** Logical id of the log group a function logs to, or null if it uses the older LogRetention resource. */
    private static String logGroupIdOf(Template t, Map<String, Object> function) {
        Object loggingConfig = function.get("LoggingConfig");
        if (loggingConfig instanceof Map<?, ?> lc && lc.containsKey("LogGroup")) {
            String ref = render(lc.get("LogGroup"));
            assertTrue(ref.startsWith("${") && ref.endsWith("}"), "LogGroup must reference this stack: " + ref);
            return ref.substring(2, ref.length() - 1);
        }
        return null;
    }

    // ---------------------------------------------------------------- runtime

    @Test
    void insightsLambdaRunsJava21OnArm64WithTheInsightsHandler() {
        assertEquals("java21", fn.get("Runtime"));
        assertEquals(List.of("arm64"), fn.get("Architectures"));
        assertEquals("dev.spainenergy.insights.adapters.in.InsightsHandler::handleRequest", fn.get("Handler"));
        assertEquals(LakehouseStack.INSIGHTS_HANDLER, fn.get("Handler"));
    }

    @Test
    void insightsLambdaIsOutsideAnyVpc() {
        assertFalse(fn.containsKey("VpcConfig"), "the insights Lambda must not be in a VPC (NAT costs)");
    }

    @Test
    void insightsLambdaTimesOutAfterThreeMinutes() {
        // ~60 s Athena polling + ~60 s Bedrock apiCallTimeout, decided in #12 (insights/CLAUDE.md).
        assertEquals(180, ((Number) fn.get("Timeout")).intValue());
    }

    @Test
    void insightsLambdaHasNoAsyncRetriesNorDeadLetterQueue() {
        assertFalse(fn.containsKey("DeadLetterConfig"), "failures are handled by the state machine");
        List<Map<String, Object>> configs = template.findResources("AWS::Lambda::EventInvokeConfig").values().stream()
                .map(InfraFixtures::props)
                .filter(p -> render(p.get("FunctionName")).contains(fnId))
                .toList();
        // Explicit 0, not absent: without an EventInvokeConfig Lambda's default of 2 async retries applies.
        assertEquals(1, configs.size(), "the insights Lambda needs exactly one EventInvokeConfig: " + configs);
        assertEquals(0, ((Number) configs.get(0).get("MaximumRetryAttempts")).intValue(), "no async retries");
        assertNull(configs.get(0).get("DestinationConfig"), "no async destination");
    }

    @Test
    void insightsLambdaHasItsOwnLogGroupWith7DayRetention() {
        String logGroupId = logGroupIdOf(template, fn);
        assertNotNull(logGroupId, "the insights Lambda must log to an explicit log group (LoggingConfig.LogGroup)");
        Map<String, Object> logGroup =
                template.findResources("AWS::Logs::LogGroup").get(logGroupId);
        assertNotNull(logGroup, "LoggingConfig must point at a log group in this stack: " + logGroupId);
        assertEquals(7, ((Number) props(logGroup).get("RetentionInDays")).intValue());

        String ingestionLogGroup = logGroupIdOf(template, function(template, ingestionFunctionId(template)));
        assertNotEquals(ingestionLogGroup, logGroupId, "insights must not share the ingestion log group");
    }

    @Test
    void insightsCodeIsItsOwnAssetNotTheIngestionJar() {
        Object insightsKey = ((Map<?, ?>) fn.get("Code")).get("S3Key");
        Object ingestionKey =
                ((Map<?, ?>) function(template, ingestionFunctionId(template)).get("Code")).get("S3Key");

        assertNotEquals(render(ingestionKey), render(insightsKey), "insights must deploy its own jar");
    }

    @Test
    void insightsCodeIsBuiltFromTheGivenInsightsJar() throws IOException {
        Path a = Files.createDirectories(tempDir.resolve("jar-a"));
        Path b = Files.createDirectories(tempDir.resolve("jar-b"));
        Path otherInsightsJar = InfraFixtures.dummySparkJar(b); // different content from dummyInsightsJar

        Template withDummy = Template.fromStack(LakehouseApp.build(
                        InfraFixtures.appWithAlertEmail(),
                        InfraFixtures.dummyJar(a),
                        InfraFixtures.dummySparkJar(a),
                        InfraFixtures.dummyInsightsJar(a))
                .lakehouse());
        Template withOther = Template.fromStack(LakehouseApp.build(
                        InfraFixtures.appWithAlertEmail(),
                        InfraFixtures.dummyJar(a),
                        InfraFixtures.dummySparkJar(a),
                        otherInsightsJar)
                .lakehouse());

        Object keyA =
                ((Map<?, ?>) function(withDummy, insightsFunctionId(withDummy)).get("Code")).get("S3Key");
        Object keyB =
                ((Map<?, ?>) function(withOther, insightsFunctionId(withOther)).get("Code")).get("S3Key");
        assertNotEquals(render(keyA), render(keyB), "a different insights jar must produce a different asset");
    }

    // ---------------------------------------------------------------- environment

    @Test
    void insightsLambdaGetsBucketNameFromTheLakeBucket() {
        String bucketId = onlyLogicalId(template, "AWS::S3::Bucket");

        assertEquals("${" + bucketId + "}", render(environment(fn).get("BUCKET_NAME")));
    }

    @Test
    void insightsLambdaGetsTheStacksAthenaWorkgroup() {
        String workGroupId = onlyLogicalId(template, "AWS::Athena::WorkGroup");
        String rendered = render(environment(fn).get("ATHENA_WORKGROUP"));

        // A literal name or a Ref to the workgroup (Ref of AWS::Athena::WorkGroup is its name); never "primary".
        assertTrue(
                rendered.equals("lakehouse") || rendered.equals("${" + workGroupId + "}"),
                "ATHENA_WORKGROUP must be the stack's workgroup: " + rendered);
        assertEquals("lakehouse", LakehouseStack.ATHENA_WORKGROUP);
    }

    @Test
    void insightsLambdaHasNoOutputLocationSinceTheWorkgroupEnforcesIt() {
        // The workgroup enforces its results location (criterion 6), so a client-side one would be ignored.
        assertFalse(environment(fn).containsKey("ATHENA_OUTPUT_LOCATION"), "no ATHENA_OUTPUT_LOCATION");
    }

    @Test
    void insightsLambdaDefaultsToTheEuClaudeHaikuInferenceProfile() {
        assertEquals(DEFAULT_MODEL, LakehouseStack.DEFAULT_BEDROCK_MODEL_ID);
        assertEquals(DEFAULT_MODEL, environment(fn).get("BEDROCK_MODEL_ID"));
        assertTrue(DEFAULT_MODEL.startsWith("eu."), "an EU cross-region inference profile (eu. prefix)");
        assertTrue(DEFAULT_MODEL.contains("claude-haiku"), "a Claude Haiku model");
    }

    @Test
    void bedrockModelIdContextOverridesTheDefault() throws IOException {
        String override = "eu.anthropic.claude-3-haiku-20240307-v1:0";
        assertEquals("bedrockModelId", LakehouseApp.BEDROCK_MODEL_ID);

        Template t = synthWithContext(Map.of(LakehouseApp.BEDROCK_MODEL_ID, override), "override-model");

        assertEquals(override, environment(function(t, insightsFunctionId(t))).get("BEDROCK_MODEL_ID"));
    }

    @Test
    void blankBedrockModelIdContextFallsBackToTheDefaultOrFails() throws IOException {
        // Edge case: "-c bedrockModelId=" must never deploy an empty model id.
        try {
            Template t = synthWithContext(Map.of(LakehouseApp.BEDROCK_MODEL_ID, "  "), "blank-model");
            Object modelId = environment(function(t, insightsFunctionId(t))).get("BEDROCK_MODEL_ID");
            assertFalse(String.valueOf(modelId).isBlank(), "BEDROCK_MODEL_ID must not be blank");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("bedrockModelId"), "the message must name the key: " + e.getMessage());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "arn:aws:bedrock:eu-west-1:123456789012:application-inference-profile/abc123",
                "arn:aws:bedrock:eu-west-1::foundation-model/anthropic.claude-haiku-4-5-20251001-v1:0",
                "inference-profile/eu.anthropic.claude-haiku-4-5-20251001-v1:0"
            })
    void bedrockModelIdThatIsAnArnFailsSynth(String value) {
        // Decided in #26: fail at synth, not with AccessDenied on the paid demo run.
        IllegalArgumentException e = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> synthWithContext(Map.of(LakehouseApp.BEDROCK_MODEL_ID, value), "arn-model"));
        assertTrue(e.getMessage().contains("bedrockModelId"), "the message must name the key: " + e.getMessage());
        assertTrue(e.getMessage().contains(value), "the message must show the value: " + e.getMessage());
    }

    @Test
    void ingestionLambdaDoesNotGetTheInsightsVariables() {
        Map<?, ?> ingestionEnv = environment(function(template, ingestionFunctionId(template)));

        assertFalse(ingestionEnv.containsKey("BEDROCK_MODEL_ID"), "ingestion must not know about Bedrock");
        assertFalse(ingestionEnv.containsKey("ATHENA_WORKGROUP"), "ingestion must not know about Athena");
    }
}
