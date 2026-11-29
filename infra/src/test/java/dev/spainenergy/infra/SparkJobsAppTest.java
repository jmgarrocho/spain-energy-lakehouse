package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.grantsOf;
import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.isSparkJarObject;
import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.render;
import static dev.spainenergy.infra.InfraFixtures.sparkJarBucket;
import static dev.spainenergy.infra.InfraFixtures.sparkJarKey;
import static dev.spainenergy.infra.InfraFixtures.sparkRoleId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.infra.InfraFixtures.Grant;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #10, criterion 2: one EMR Serverless Spark application in the {@code Lakehouse} stack, and the Spark jar as
 * a CDK S3 asset that only {@code SparkJobRole} can read.
 */
class SparkJobsAppTest {

    private static final String APPLICATION = "AWS::EMRServerless::Application";

    @TempDir
    static Path tempDir;

    private static LakehouseStack stack;
    private static Template template;
    private static String applicationId;
    private static Map<String, Object> application;

    @BeforeAll
    static void synth() throws IOException {
        stack = InfraFixtures.synth(tempDir).lakehouse();
        template = Template.fromStack(stack);
        applicationId = onlyLogicalId(template, APPLICATION);
        application = props(template.findResources(APPLICATION).get(applicationId));
    }

    // ---------------------------------------------------------------- the application

    @Test
    void stackHasOneSparkEmrServerlessApplication() {
        template.resourceCountIs(APPLICATION, 1);
        assertTrue("SPARK".equalsIgnoreCase(String.valueOf(application.get("Type"))), "Type: " + application);
    }

    @Test
    void applicationUsesAPinnedEmr7Release() {
        String label = String.valueOf(application.get("ReleaseLabel"));

        assertTrue(label.matches("emr-7\\.\\d+\\.\\d+"), "ReleaseLabel must be a pinned emr-7.x.y, was " + label);
        assertEquals(SparkJobs.RELEASE_LABEL, label, "the release lives in one constant");
    }

    @Test
    void applicationRunsOnArm64() {
        assertEquals("ARM64", application.get("Architecture"));
    }

    @Test
    void applicationHasNoNetworkConfiguration() {
        // No VPC: a VPC would need a NAT Gateway to reach S3/Glue over the internet (cost guardrail).
        assertFalse(application.containsKey("NetworkConfiguration"), "no NetworkConfiguration: " + application);
    }

    @Test
    void applicationAutoStopsAfterAShortIdleTime() {
        Map<?, ?> autoStop = (Map<?, ?>) application.get("AutoStopConfiguration");

        assertNotNull(autoStop, "AutoStopConfiguration must be explicit");
        assertEquals(Boolean.TRUE, autoStop.get("Enabled"), "auto-stop must be enabled: " + autoStop);
        Object idle = autoStop.get("IdleTimeoutMinutes");
        assertTrue(idle instanceof Number, "IdleTimeoutMinutes must be set: " + autoStop);
        int minutes = ((Number) idle).intValue();
        // EMR's default is 15 minutes; "short" means no longer than that.
        assertTrue(minutes >= 1 && minutes <= 15, "idle timeout must be short (1..15 min), was " + minutes);
    }

    @Test
    void applicationHasAMaximumCapacityCap() {
        Map<?, ?> max = (Map<?, ?>) application.get("MaximumCapacity");

        assertNotNull(max, "MaximumCapacity must cap what a runaway job can spend");
        assertFalse(String.valueOf(max.get("Cpu")).isBlank() || max.get("Cpu") == null, "Cpu cap: " + max);
        assertFalse(String.valueOf(max.get("Memory")).isBlank() || max.get("Memory") == null, "Memory cap: " + max);
    }

    @Test
    void applicationHasNoPreInitializedCapacity() {
        // Pre-initialized workers bill while the application is started; demo runs do not need them.
        Object initial = application.get("InitialCapacity");
        assertTrue(initial == null || InfraFixtures.asList(initial).isEmpty(), "no InitialCapacity: " + initial);
    }

    @Test
    void sparkJobsConstructExposesTheApplicationId() {
        String rendered = render(stack.resolve(stack.sparkJobs().applicationId()));

        assertTrue(
                rendered.equals("${" + applicationId + ".ApplicationId}")
                        || rendered.equals("${" + applicationId + "}"),
                "applicationId() must point at " + applicationId + ", was " + rendered);
    }

    // ---------------------------------------------------------------- the jar asset

    @Test
    void sparkJarIsACdkS3FileAsset() {
        var jar = stack.sparkJobs().jar();

        assertTrue(jar.getIsFile(), "the Spark jar must be a file asset, not a zipped directory");
        assertTrue(sparkJarKey(stack).endsWith(".jar"), "object key: " + sparkJarKey(stack));
    }

    @Test
    void sparkJarAssetIsNotTheIngestionLambdaAsset() {
        Map<?, ?> code = (Map<?, ?>)
                props(template.findResources("AWS::Lambda::Function").get(ingestionFunctionId(template)))
                        .get("Code");

        assertNotEquals(render(code.get("S3Key")), sparkJarKey(stack));
    }

    @Test
    void sparkJobRoleCanReadTheSparkJar() {
        List<Grant> grants = grantsOf(template, sparkRoleId(template));

        assertTrue(
                grants.stream().anyMatch(g -> g.allows("s3:GetObject") && isSparkJarObject(stack, g.resource())),
                "SparkJobRole must be able to s3:GetObject the jar asset: " + grants);
    }

    @Test
    void sparkJobRoleMayOnlyGetTheJarObjectInTheStagingBucket() {
        // Explicit statement, not asset.grantRead (which adds s3:GetBucket*, s3:List* and the whole bucket).
        String stagingBucket = sparkJarBucket(stack);
        for (Grant g : grantsOf(template, sparkRoleId(template))) {
            if (g.resource().contains(stagingBucket)) {
                assertEquals("s3:GetObject", g.action(), "only s3:GetObject on the staging bucket: " + g);
                assertTrue(isSparkJarObject(stack, g.resource()), "only the Spark jar object, not the bucket: " + g);
            }
        }
    }

    @Test
    void noOtherRoleCanReadTheSparkJar() {
        String sparkRole = sparkRoleId(template);
        String stagingBucket = sparkJarBucket(stack);
        String key = sparkJarKey(stack);

        for (String roleId : template.findResources("AWS::IAM::Role").keySet()) {
            if (roleId.equals(sparkRole)) {
                continue;
            }
            for (Grant g : grantsOf(template, roleId)) {
                boolean touchesJar =
                        g.resource().contains(stagingBucket) || g.resource().contains(key);
                // A wildcard on every object or on a bucket name pattern would also reach the jar.
                boolean wildcard = g.resource().equals("*") || g.resource().matches("arn:[^:]*:s3:::[^/]*\\*.*");
                assertFalse(
                        (touchesJar || wildcard) && g.isService("s3"), roleId + " must not reach the Spark jar: " + g);
            }
        }
    }
}
