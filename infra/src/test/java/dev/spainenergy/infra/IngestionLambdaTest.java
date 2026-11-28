package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.render;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Match;
import software.amazon.awscdk.assertions.Template;

/** Criterion 2: ingestion Lambda within cost guardrails. */
class IngestionLambdaTest {

    @TempDir
    static Path tempDir;

    private static Template lakehouse;
    private static List<Template> allStacks;

    @BeforeAll
    static void synth() throws IOException {
        LakehouseApp.Stacks stacks = InfraFixtures.synth(tempDir);
        lakehouse = Template.fromStack(stacks.lakehouse());
        allStacks = List.of(lakehouse, Template.fromStack(stacks.budget()));
    }

    @Test
    void ingestionLambdaRunsJava21OnArm64WithIngestionHandler() {
        Map<String, Object> fn =
                props(lakehouse.findResources("AWS::Lambda::Function").get(ingestionFunctionId(lakehouse)));

        assertEquals("java21", fn.get("Runtime"));
        assertEquals(List.of("arm64"), fn.get("Architectures"));
        assertTrue(String.valueOf(fn.get("Handler")).contains("IngestionHandler"));
    }

    @Test
    void ingestionLambdaTimesOutAfter120Seconds() {
        Map<String, Object> fn =
                props(lakehouse.findResources("AWS::Lambda::Function").get(ingestionFunctionId(lakehouse)));

        // 40 s worst case per REE dataset (10 s connect + 30 s deadline): room for 2-3 datasets (decided in #5).
        assertEquals(120, ((Number) fn.get("Timeout")).intValue());
    }

    @Test
    void ingestionLambdaGetsBucketNameFromTheBucket() {
        String bucketId = onlyLogicalId(lakehouse, "AWS::S3::Bucket");
        Map<String, Object> fn =
                props(lakehouse.findResources("AWS::Lambda::Function").get(ingestionFunctionId(lakehouse)));

        Map<?, ?> variables = (Map<?, ?>) ((Map<?, ?>) fn.get("Environment")).get("Variables");
        assertEquals("${" + bucketId + "}", render(variables.get("BUCKET_NAME")));
    }

    @Test
    void ingestionLambdaHasNoVpc() {
        Map<String, Object> fn =
                props(lakehouse.findResources("AWS::Lambda::Function").get(ingestionFunctionId(lakehouse)));

        assertFalse(fn.containsKey("VpcConfig"), "the ingestion Lambda must not be in a VPC (NAT costs)");
    }

    @Test
    void ingestionLambdaHasLogGroupWith7DayRetention() {
        String fnId = ingestionFunctionId(lakehouse);
        Map<String, Object> fn =
                props(lakehouse.findResources("AWS::Lambda::Function").get(fnId));

        Object loggingConfig = fn.get("LoggingConfig");
        if (loggingConfig instanceof Map<?, ?> lc && lc.containsKey("LogGroup")) {
            String logGroupRef = render(lc.get("LogGroup"));
            String logGroupId = logGroupRef.substring(2, logGroupRef.length() - 1);
            Map<String, Object> logGroup =
                    lakehouse.findResources("AWS::Logs::LogGroup").get(logGroupId);
            assertTrue(logGroup != null, "LoggingConfig must point at a log group in this stack: " + logGroupRef);
            assertEquals(7, ((Number) props(logGroup).get("RetentionInDays")).intValue());
        } else {
            // Fallback: the (older) logRetention custom resource on /aws/lambda/<function>.
            lakehouse.hasResourceProperties(
                    "Custom::LogRetention",
                    Match.objectLike(Map.of(
                            "LogGroupName",
                            Match.objectLike(Map.of(
                                    "Fn::Join",
                                    Match.arrayWith(List.of(Match.arrayWith(List.of(Map.of("Ref", fnId))))))),
                            "RetentionInDays",
                            7)));
        }
    }

    @Test
    void noLambdaInAnyStackIsInAVpc() {
        for (Template template : allStacks) {
            template.findResources("AWS::Lambda::Function")
                    .forEach((id, fn) -> assertFalse(props(fn).containsKey("VpcConfig"), id + " must not be in a VPC"));
        }
    }

    @Test
    void everyLogGroupInAnyStackKeeps7Days() {
        for (Template template : allStacks) {
            template.findResources("AWS::Logs::LogGroup")
                    .forEach((id, lg) -> assertEquals(
                            7,
                            ((Number) props(lg).get("RetentionInDays")).intValue(),
                            id + " must keep logs 7 days (a missing retention means never expire)"));
            template.findResources("Custom::LogRetention")
                    .forEach((id, lr) -> assertEquals(
                            7, ((Number) props(lr).get("RetentionInDays")).intValue(), id + " must be 7 days"));
        }
    }
}
