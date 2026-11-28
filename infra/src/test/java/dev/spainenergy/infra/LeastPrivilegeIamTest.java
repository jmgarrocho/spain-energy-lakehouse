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
import java.util.ArrayList;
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

    private static Template template;
    private static String bucketArn;
    private static String queueArn;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
        bucketArn = "${" + onlyLogicalId(template, "AWS::S3::Bucket") + ".Arn}";
        queueArn = "${" + onlyLogicalId(template, "AWS::SQS::Queue") + ".Arn}";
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
    void ingestionRoleHasNothingBeyondBronzeWriteAndItsDeadLetterQueue() {
        // The only non-S3 permission tolerated is sending failed async events to the DLQ (criterion 5).
        for (Grant g : grantsOf(template, roleIdOfFunction(template, ingestionFunctionId(template)))) {
            boolean bronzePut = g.action().equals("s3:PutObject");
            boolean dlqSend =
                    g.action().equals("sqs:SendMessage") && g.resource().equals(queueArn);
            assertTrue(bronzePut || dlqSend, "unexpected ingestion permission: " + g);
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
        List<String> ids = new ArrayList<>();
        template.findResources("AWS::IAM::Role").forEach((id, role) -> {
            if (String.valueOf(props(role).get("AssumeRolePolicyDocument")).contains("emr-serverless.amazonaws.com")) {
                ids.add(id);
            }
        });
        assertEquals(1, ids.size(), "expected exactly one role trusted by EMR Serverless, found " + ids);
        return ids.get(0);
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
        List<String> allowed = List.of(bucketArn + "/bronze/*", bucketArn + "/silver/*", bucketArn + "/gold/*");
        for (Grant g : grantsOf(template, sparkRoleId())) {
            if (g.isService("s3") && g.action().toLowerCase().contains("object")) {
                assertTrue(allowed.contains(g.resource()), "object action outside bronze/silver/gold: " + g);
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
