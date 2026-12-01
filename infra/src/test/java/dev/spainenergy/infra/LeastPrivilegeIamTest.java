package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.grantsOf;
import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.roleIdOfFunction;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.infra.InfraFixtures.Grant;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Template;

/**
 * Criterion 3: least-privilege IAM.
 *
 * <p>Grants are flattened to (action, resource) pairs; resources render as e.g. {@code ${Bucket.Arn}/bronze/*}.
 */
class LeastPrivilegeIamTest {

    @TempDir
    static Path tempDir;

    private static LakehouseStack stack;
    private static Template template;
    private static String bucketArn;

    @BeforeAll
    static void synth() throws IOException {
        stack = InfraFixtures.synth(tempDir).lakehouse();
        template = Template.fromStack(stack);
        bucketArn = "${" + onlyLogicalId(template, "AWS::S3::Bucket") + ".Arn}";
    }

    // ---------------------------------------------------------------- ingestion role

    @Test
    void ingestionRoleMayOnlyPutObjectUnderBronze() {
        List<Grant> grants = grantsOf(template, roleIdOfFunction(template, ingestionFunctionId(template)));

        List<Grant> s3 = grants.stream().filter(g -> g.isService("s3")).toList();
        assertFalse(s3.isEmpty(), "the ingestion role must be able to write bronze");
        for (Grant g : s3) {
            assertEquals("s3:PutObject", g.action(), "ingestion S3 action not allowed: " + g);
            assertEquals(bucketArn + "/bronze/*", g.resource(), "ingestion may only write bronze/*: " + g);
        }
    }

    @Test
    void ingestionRoleHasNothingBeyondBronzeWriteAndTheAemetKeyRead() {
        // Since #9 the Lambda has no DLQ of its own (failures are handled by the state machine), so no sqs:SendMessage.
        // Since #35 it also reads the AEMET API key: one ssm:GetParameter, checked in detail in
        // AemetIngestionLambdaTest.
        for (Grant g : grantsOf(template, roleIdOfFunction(template, ingestionFunctionId(template)))) {
            assertTrue(
                    g.action().equals("s3:PutObject") || g.action().equals("ssm:GetParameter"),
                    "unexpected ingestion permission: " + g);
        }
    }

    @Test
    void ingestionRoleHasOnlyTheBasicExecutionManagedPolicy() {
        // Managed policies are not in grantsOf: a later AmazonS3FullAccess must not slip through.
        String roleId = roleIdOfFunction(template, ingestionFunctionId(template));
        Object managed = props(template.findResources("AWS::IAM::Role").get(roleId))
                .getOrDefault("ManagedPolicyArns", List.of());
        List<String> rendered = InfraFixtures.asList(managed).stream()
                .map(InfraFixtures::render)
                .toList();
        assertEquals(
                List.of("arn:${AWS::Partition}:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole"),
                rendered,
                "the ingestion role may only have the CloudWatch Logs basic execution policy");
        template.findResources("AWS::IAM::ManagedPolicy")
                .forEach((id, policy) -> assertFalse(
                        String.valueOf(props(policy).get("Roles")).contains(roleId),
                        "customer managed policy " + id + " attached to the ingestion role"));
    }

    // ---------------------------------------------------------------- Spark job role

    private static String sparkRoleId() {
        return InfraFixtures.sparkRoleId(template);
    }

    private static boolean allowsOn(List<Grant> grants, String action, String resource) {
        return grants.stream().anyMatch(g -> g.allows(action) && g.resource().equals(resource));
    }

    @Test
    void sparkRoleIsTrustedByEmrServerless() {
        sparkRoleId();
    }

    @Test
    void sparkRoleReadsBronzeButCannotWriteIt() {
        List<Grant> grants = grantsOf(template, sparkRoleId());
        String bronze = bucketArn + "/bronze/*";

        assertTrue(allowsOn(grants, "s3:GetObject", bronze), "Spark must read bronze/*");
        assertFalse(allowsOn(grants, "s3:PutObject", bronze), "Spark must not write bronze");
        assertFalse(allowsOn(grants, "s3:DeleteObject", bronze), "Spark must not delete bronze");
    }

    @Test
    void sparkRoleReadsAndWritesSilverAndGold() {
        List<Grant> grants = grantsOf(template, sparkRoleId());

        for (String layer : List.of("silver", "gold")) {
            String objects = bucketArn + "/" + layer + "/*";
            assertTrue(allowsOn(grants, "s3:GetObject", objects), "Spark must read " + layer + "/*");
            assertTrue(allowsOn(grants, "s3:PutObject", objects), "Spark must write " + layer + "/*");
            assertTrue(
                    allowsOn(grants, "s3:AbortMultipartUpload", objects),
                    "Spark must abort its failed uploads under " + layer + "/*");
        }
    }

    @Test
    void sparkRoleObjectAccessIsLimitedToTheThreeLayers() {
        // Since #10 the role also reads its own jar (one object of the CDK staging bucket), see SparkJobsAppTest.
        List<String> allowed = List.of(bucketArn + "/bronze/*", bucketArn + "/silver/*", bucketArn + "/gold/*");
        for (Grant g : grantsOf(template, sparkRoleId())) {
            if (g.isService("s3") && g.action().toLowerCase().contains("object")) {
                boolean readsItsJar =
                        g.action().equals("s3:GetObject") && InfraFixtures.isSparkJarObject(stack, g.resource());
                assertTrue(
                        allowed.contains(g.resource()) || readsItsJar,
                        "object action outside bronze/silver/gold and the Spark jar: " + g);
            }
        }
    }

    @Test
    void sparkRoleUsesGlueTableActionsOnSilverAndGoldOnly() {
        List<Grant> glue = grantsOf(template, sparkRoleId()).stream()
                .filter(g -> g.isService("glue"))
                .toList();

        for (String action : List.of("glue:GetTable", "glue:CreateTable", "glue:UpdateTable")) {
            assertTrue(glue.stream().anyMatch(g -> g.allows(action)), "Spark needs " + action);
        }
        // Exact ARNs: a looser check would accept database/silver_tmp or table/goldx/* (decided in #5).
        String prefix = "arn:${AWS::Partition}:glue:${AWS::Region}:${AWS::AccountId}:";
        Set<String> expected = Set.of(
                prefix + "catalog",
                prefix + "database/silver",
                prefix + "database/gold",
                prefix + "table/silver/*",
                prefix + "table/gold/*");
        Set<String> actual = glue.stream().map(Grant::resource).collect(Collectors.toSet());
        assertEquals(expected, actual, "Glue access must be exactly the catalog and the silver/gold databases");
    }

    @Test
    void sparkRoleCannotCreateOrDeleteDatabases() {
        for (Grant g : grantsOf(template, sparkRoleId())) {
            assertFalse(g.allows("glue:CreateDatabase"), "no glue:CreateDatabase: " + g);
            assertFalse(g.allows("glue:DeleteDatabase"), "no glue:DeleteDatabase: " + g);
        }
    }

    @Test
    void sparkRoleHasNoWildcardAction() {
        for (Grant g : grantsOf(template, sparkRoleId())) {
            assertFalse(g.action().equals("*") || g.action().endsWith(":*"), "wildcard action: " + g);
        }
        assertFalse(
                props(template.findResources("AWS::IAM::Role").get(sparkRoleId()))
                        .containsKey("ManagedPolicyArns"),
                "no broad managed policies on the Spark role");
    }
}
