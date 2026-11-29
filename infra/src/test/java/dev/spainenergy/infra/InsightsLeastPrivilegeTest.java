package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.allowStatementsOf;
import static dev.spainenergy.infra.InfraFixtures.grantsOf;
import static dev.spainenergy.infra.InfraFixtures.insightsFunctionId;
import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.roleIdOfFunction;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.infra.InfraFixtures.Grant;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #26, criterion 2: the insights role has only the four Athena query actions on the stack's workgroup; Glue
 * {@code GetDatabase}/{@code GetTable} on {@code gold}; S3 read on {@code gold/*}, read/write on
 * {@code athena-results/*}, {@code s3:PutObject} on {@code insights/daily_summary/*}; {@code bedrock:InvokeModel}
 * on the configured inference profile and its foundation model. No {@code *} action, no {@code Resource: *}.
 *
 * <p>Bucket-level reads Athena needs ({@code s3:ListBucket} on the two prefixes, {@code s3:GetBucketLocation}) are
 * accepted as part of "read" (infra/CLAUDE.md, #26; unverified until the demo run).
 */
class InsightsLeastPrivilegeTest {

    private static final String DEFAULT_MODEL = "eu.anthropic.claude-haiku-4-5-20251001-v1:0";
    private static final String FOUNDATION_MODEL = "anthropic.claude-haiku-4-5-20251001-v1:0";

    private static final Set<String> ATHENA_ACTIONS = Set.of(
            "athena:StartQueryExecution",
            "athena:GetQueryExecution",
            "athena:GetQueryResults",
            "athena:StopQueryExecution");

    private static final String PARTITION = "${AWS::Partition}";
    private static final String GLUE = "arn:" + PARTITION + ":glue:${AWS::Region}:${AWS::AccountId}:";

    @TempDir
    static Path tempDir;

    private static Template template;
    private static String roleId;
    private static List<Grant> grants;
    private static String bucketArn;
    private static String workGroupId;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
        roleId = roleIdOfFunction(template, insightsFunctionId(template));
        grants = grantsOf(template, roleId);
        bucketArn = "${" + onlyLogicalId(template, "AWS::S3::Bucket") + ".Arn}";
        workGroupId = onlyLogicalId(template, "AWS::Athena::WorkGroup");
    }

    private static List<Grant> grantsFor(String service) {
        return grants.stream().filter(g -> g.isService(service)).toList();
    }

    private static boolean isWorkGroup(String resource) {
        String prefix = "arn:" + PARTITION + ":athena:${AWS::Region}:${AWS::AccountId}:workgroup/";
        return resource.equals(prefix + "lakehouse") || resource.equals(prefix + "${" + workGroupId + "}");
    }

    private static Set<String> bedrockResources(List<Grant> g) {
        return g.stream()
                .filter(x -> x.isService("bedrock"))
                .map(Grant::resource)
                .collect(Collectors.toSet());
    }

    private static List<Grant> grantsWithModel(String modelId, String dirName) throws IOException {
        Path dir = Files.createDirectories(tempDir.resolve(dirName));
        Template t = Template.fromStack(InfraFixtures.synth(
                        InfraFixtures.appWithContext(Map.of(
                                "alertEmail", InfraFixtures.ALERT_EMAIL, LakehouseApp.BEDROCK_MODEL_ID, modelId)),
                        dir)
                .lakehouse());
        return grantsOf(t, roleIdOfFunction(t, insightsFunctionId(t)));
    }

    // ---------------------------------------------------------------- Athena

    @Test
    void insightsRoleHasExactlyTheFourAthenaQueryActionsOnTheStacksWorkgroup() {
        List<Grant> athena = grantsFor("athena");

        assertEquals(
                ATHENA_ACTIONS,
                athena.stream().map(Grant::action).collect(Collectors.toSet()),
                "Athena actions must be exactly the four query actions (StopQueryExecution: bounded polling, #12)");
        for (Grant g : athena) {
            assertTrue(isWorkGroup(g.resource()), "Athena only on the lakehouse workgroup: " + g);
        }
    }

    @Test
    void insightsRoleCannotUseThePrimaryWorkgroup() {
        for (Grant g : grantsFor("athena")) {
            assertFalse(g.resource().endsWith("workgroup/primary"), "no access to the primary workgroup: " + g);
        }
    }

    // ---------------------------------------------------------------- Glue

    @Test
    void insightsRoleReadsOnlyTheGoldDatabaseAndItsTablesInGlue() {
        List<Grant> glue = grantsFor("glue");

        assertEquals(
                Set.of("glue:GetDatabase", "glue:GetTable"),
                glue.stream().map(Grant::action).collect(Collectors.toSet()),
                "Glue actions must be exactly GetDatabase and GetTable");
        Set<String> resources = glue.stream().map(Grant::resource).collect(Collectors.toSet());
        assertTrue(resources.contains(GLUE + "database/gold"), "needs the gold database: " + resources);
        assertTrue(resources.contains(GLUE + "table/gold/*"), "needs the gold tables: " + resources);
        // Exact ARNs: the catalog ARN is accepted (Glue authorizes GetTable on it too, as for the Spark role).
        Set<String> allowed = Set.of(GLUE + "catalog", GLUE + "database/gold", GLUE + "table/gold/*");
        assertTrue(allowed.containsAll(resources), "Glue only on gold: " + resources);
    }

    @Test
    void insightsRoleCannotWriteGlueNorTouchSilver() {
        for (Grant g : grantsFor("glue")) {
            for (String write : List.of(
                    "glue:CreateTable",
                    "glue:UpdateTable",
                    "glue:DeleteTable",
                    "glue:CreateDatabase",
                    "glue:DeleteDatabase",
                    "glue:BatchCreatePartition",
                    "glue:UpdatePartition")) {
                assertFalse(g.allows(write), "no Glue write (" + write + "): " + g);
            }
            assertFalse(g.resource().contains("silver"), "no access to silver: " + g);
        }
    }

    // ---------------------------------------------------------------- S3

    @Test
    void insightsRoleReadsGoldObjects() {
        assertTrue(
                grants.stream()
                        .anyMatch(g -> g.allows("s3:GetObject") && g.resource().equals(bucketArn + "/gold/*")),
                "insights (through Athena) must read gold/*");
    }

    @Test
    void insightsRoleCannotWriteGold() {
        for (Grant g : grantsFor("s3")) {
            if (g.resource().equals(bucketArn + "/gold/*")) {
                assertEquals("s3:GetObject", g.action(), "gold/* is read only: " + g);
            }
        }
    }

    @Test
    void insightsRoleReadsAndWritesAthenaResults() {
        String results = bucketArn + "/athena-results/*";

        assertTrue(
                grants.stream()
                        .anyMatch(g -> g.allows("s3:GetObject") && g.resource().equals(results)),
                "Athena must read its results");
        assertTrue(
                grants.stream()
                        .anyMatch(g -> g.allows("s3:PutObject") && g.resource().equals(results)),
                "Athena must write its results");
    }

    @Test
    void insightsRoleMayOnlyPutObjectUnderInsightsDailySummary() {
        String summaries = bucketArn + "/insights/daily_summary/*";

        assertTrue(
                grants.stream()
                        .anyMatch(g -> g.action().equals("s3:PutObject")
                                && g.resource().equals(summaries)),
                "the Lambda must write insights/daily_summary/*");
        for (Grant g : grantsFor("s3")) {
            if (g.resource().equals(summaries)) {
                assertEquals("s3:PutObject", g.action(), "insights/daily_summary/* is write only: " + g);
            }
            if (g.allows("s3:PutObject")) {
                assertTrue(
                        g.resource().equals(summaries) || g.resource().equals(bucketArn + "/athena-results/*"),
                        "PutObject only on insights/daily_summary/* and athena-results/*: " + g);
            }
        }
    }

    @Test
    void insightsRoleObjectAccessIsLimitedToGoldAthenaResultsAndSummaries() {
        Map<String, Set<String>> allowedByResource = Map.of(
                bucketArn + "/gold/*", Set.of("s3:GetObject"),
                bucketArn + "/athena-results/*",
                        Set.of(
                                "s3:GetObject",
                                "s3:PutObject",
                                "s3:AbortMultipartUpload",
                                "s3:ListMultipartUploadParts"),
                bucketArn + "/insights/daily_summary/*", Set.of("s3:PutObject"));
        Set<String> bucketLevel = Set.of("s3:ListBucket", "s3:GetBucketLocation", "s3:ListBucketMultipartUploads");

        for (Grant g : grantsFor("s3")) {
            boolean objectGrant =
                    allowedByResource.getOrDefault(g.resource(), Set.of()).contains(g.action());
            boolean bucketGrant = g.resource().equals(bucketArn) && bucketLevel.contains(g.action());
            assertTrue(objectGrant || bucketGrant, "unexpected S3 permission: " + g);
        }
    }

    @Test
    void insightsRoleCannotDeleteObjectsNorReadBronzeOrSilver() {
        for (Grant g : grantsFor("s3")) {
            assertFalse(g.allows("s3:DeleteObject"), "no DeleteObject: " + g);
            assertFalse(g.resource().contains("/bronze/") || g.resource().contains("/silver/"), "no raw layers: " + g);
        }
    }

    @Test
    void insightsRoleListBucketIsLimitedToGoldAndAthenaResultsPrefixes() {
        // A bucket-level ListBucket without a prefix condition would list bronze and silver keys too.
        for (Map<?, ?> st : allowStatementsOf(template, roleId)) {
            List<String> actions = InfraFixtures.asList(st.get("Action")).stream()
                    .map(String::valueOf)
                    .toList();
            if (actions.contains("s3:ListBucket")) {
                String condition = String.valueOf(st.get("Condition"));
                assertTrue(condition.contains("s3:prefix"), "ListBucket needs an s3:prefix condition: " + st);
                assertFalse(
                        condition.contains("bronze") || condition.contains("silver"),
                        "ListBucket only on gold/ and athena-results/: " + st);
            }
        }
    }

    // ---------------------------------------------------------------- Bedrock

    @Test
    void insightsRoleInvokesOnlyTheDefaultInferenceProfileAndItsFoundationModel() {
        List<Grant> bedrock = grantsFor("bedrock");

        for (Grant g : bedrock) {
            assertEquals("bedrock:InvokeModel", g.action(), "only InvokeModel: " + g);
        }
        assertEquals(
                Set.of(
                        "arn:" + PARTITION + ":bedrock:${AWS::Region}:${AWS::AccountId}:inference-profile/"
                                + DEFAULT_MODEL,
                        // The EU profile routes to any EU region, so the model is granted in every region.
                        "arn:" + PARTITION + ":bedrock:*::foundation-model/" + FOUNDATION_MODEL),
                bedrockResources(bedrock));
    }

    @Test
    void insightsRoleFollowsAnOverriddenInferenceProfile() throws IOException {
        String profile = "eu.anthropic.claude-3-haiku-20240307-v1:0";
        List<Grant> g = grantsWithModel(profile, "profile-override");

        assertEquals(
                Set.of(
                        "arn:" + PARTITION + ":bedrock:${AWS::Region}:${AWS::AccountId}:inference-profile/" + profile,
                        "arn:" + PARTITION + ":bedrock:*::foundation-model/anthropic.claude-3-haiku-20240307-v1:0"),
                bedrockResources(g));
        assertFalse(bedrockResources(g).stream().anyMatch(r -> r.contains("haiku-4-5")), "the default must be gone");
    }

    @Test
    void plainModelIdGetsOnlyItsFoundationModelInTheStackRegion() throws IOException {
        String model = "anthropic.claude-3-haiku-20240307-v1:0";

        assertEquals(
                Set.of("arn:" + PARTITION + ":bedrock:${AWS::Region}::foundation-model/" + model),
                bedrockResources(grantsWithModel(model, "plain-model")));
    }

    // ---------------------------------------------------------------- the whole role

    @Test
    void insightsRoleHasNothingElse() {
        Set<String> services = grants.stream()
                .map(g -> g.action().substring(0, g.action().indexOf(':')))
                .collect(Collectors.toSet());

        assertTrue(Set.of("athena", "glue", "s3", "bedrock").containsAll(services), "unexpected services: " + services);
    }

    @Test
    void insightsRoleHasNoWildcardActionAndNoWildcardResource() {
        assertFalse(grants.isEmpty(), "the insights role needs its grants");
        for (Grant g : grants) {
            assertFalse(g.action().equals("*") || g.action().endsWith(":*"), "wildcard action: " + g);
            assertFalse(g.action().contains("*"), "no action pattern: " + g);
            assertFalse(g.resource().equals("*"), "Resource: * is not allowed: " + g);
        }
    }

    @Test
    void insightsRoleHasOnlyTheBasicExecutionManagedPolicy() {
        Object managed = props(template.findResources("AWS::IAM::Role").get(roleId))
                .getOrDefault("ManagedPolicyArns", List.of());
        List<String> rendered = InfraFixtures.asList(managed).stream()
                .map(InfraFixtures::render)
                .toList();

        assertEquals(
                List.of("arn:${AWS::Partition}:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole"),
                rendered,
                "the insights role may only have the CloudWatch Logs basic execution policy");
    }

    @Test
    void insightsRoleIsNotTheIngestionRole() {
        String ingestionRole = roleIdOfFunction(template, InfraFixtures.ingestionFunctionId(template));

        assertFalse(roleId.equals(ingestionRole), "insights needs its own role");
        for (Grant g : grantsOf(template, ingestionRole)) {
            assertFalse(
                    g.isService("bedrock") || g.isService("athena"), "ingestion must not get insights grants: " + g);
        }
    }
}
