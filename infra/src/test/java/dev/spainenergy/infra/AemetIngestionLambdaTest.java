package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.allowStatementsOf;
import static dev.spainenergy.infra.InfraFixtures.grantsOf;
import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.insightsFunctionId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.roleIdOfFunction;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.infra.InfraFixtures.Grant;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #35, criterion 1: the ingestion Lambda gets {@code AEMET_API_KEY_PARAMETER} (default
 * {@code /spain-energy-lakehouse/aemet-api-key}, overridable with {@code -c aemetApiKeyParameter=<name>}) and its
 * role may only {@code ssm:GetParameter} that one parameter; an invalid SSM name fails synth.
 */
class AemetIngestionLambdaTest {

    private static final String DEFAULT_PARAMETER = "/spain-energy-lakehouse/aemet-api-key";

    @TempDir
    static Path tempDir;

    private static Template template;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
    }

    // ---------------------------------------------------------------- helpers

    private static Template synthWithParameter(Object value, String dirName) throws IOException {
        Map<String, Object> context = new HashMap<>(Map.of("alertEmail", InfraFixtures.ALERT_EMAIL));
        context.put(LakehouseApp.AEMET_API_KEY_PARAMETER, value);
        Path dir = Files.createDirectories(tempDir.resolve(dirName));
        return Template.fromStack(
                InfraFixtures.synth(InfraFixtures.appWithContext(context), dir).lakehouse());
    }

    private static Map<?, ?> environment(Template t, String functionId) {
        Map<String, Object> fn = props(t.findResources("AWS::Lambda::Function").get(functionId));
        Map<?, ?> env = (Map<?, ?>) fn.get("Environment");
        assertNotNull(env, functionId + " needs an Environment");
        return (Map<?, ?>) env.get("Variables");
    }

    private static List<Grant> ingestionGrants(Template t) {
        return grantsOf(t, roleIdOfFunction(t, ingestionFunctionId(t)));
    }

    private static List<Grant> ssmGrants(Template t) {
        return ingestionGrants(t).stream().filter(g -> g.isService("ssm")).toList();
    }

    /** {@code arn:<partition>:ssm:<region>:<account>:parameter/<name without its leading slash>}, exactly. */
    private static void assertParameterArn(String name, String resource) {
        String path = name.startsWith("/") ? name.substring(1) : name;
        // A segment is a literal without ':' or a rendered pseudo parameter such as ${AWS::Partition}.
        String segment = "(?:\\$\\{[^}]+\\}|[^:$]+)";
        Pattern arn = Pattern.compile(
                "^arn:" + segment + ":ssm:" + segment + ":" + segment + ":parameter/" + Pattern.quote(path) + "$");
        assertTrue(arn.matcher(resource).matches(), "expected the ARN of parameter " + name + ", was " + resource);
        assertFalse(resource.contains("parameter//"), "never a double slash: " + resource);
        assertFalse(resource.contains("*"), "no wildcard in the parameter ARN: " + resource);
    }

    // ================================================================ environment

    @Test
    void contextKeyAndDefaultParameterNameAreTheDocumentedOnes() {
        assertEquals("aemetApiKeyParameter", LakehouseApp.AEMET_API_KEY_PARAMETER);
        assertEquals(DEFAULT_PARAMETER, LakehouseStack.DEFAULT_AEMET_API_KEY_PARAMETER);
    }

    @Test
    void ingestionLambdaGetsTheDefaultAemetApiKeyParameterName() {
        assertEquals(
                DEFAULT_PARAMETER,
                environment(template, ingestionFunctionId(template)).get("AEMET_API_KEY_PARAMETER"));
    }

    @Test
    void ingestionLambdaKeepsBucketNameNextToTheAemetParameter() {
        assertTrue(environment(template, ingestionFunctionId(template)).containsKey("BUCKET_NAME"));
    }

    @Test
    void aemetApiKeyParameterContextOverridesTheDefault() throws IOException {
        Template t = synthWithParameter("/other/aemet-key", "override");

        assertEquals("/other/aemet-key", environment(t, ingestionFunctionId(t)).get("AEMET_API_KEY_PARAMETER"));
        List<Grant> ssm = ssmGrants(t);
        assertEquals(1, ssm.size(), "one SSM grant: " + ssm);
        assertParameterArn("/other/aemet-key", ssm.get(0).resource());
    }

    @Test
    void ingestionLambdaEnvironmentNeverHoldsTheKeyItself() {
        // The Lambda reads the SecureString at run time: only the parameter name is in the template.
        Map<?, ?> env = environment(template, ingestionFunctionId(template));
        assertFalse(env.containsKey("AEMET_API_KEY"), "the key itself must never be an environment variable");
    }

    @Test
    void insightsLambdaDoesNotGetTheAemetParameter() {
        assertFalse(environment(template, insightsFunctionId(template)).containsKey("AEMET_API_KEY_PARAMETER"));
    }

    @Test
    void stackDoesNotCreateTheParameter() {
        // The SecureString is created by hand with put-parameter before deploying (CloudFormation cannot create one).
        template.resourceCountIs("AWS::SSM::Parameter", 0);
    }

    // ================================================================ IAM

    @Test
    void ingestionRoleMayGetOnlyTheAemetParameter() {
        List<Grant> ssm = ssmGrants(template);

        assertEquals(1, ssm.size(), "exactly one SSM grant: " + ssm);
        assertEquals("ssm:GetParameter", ssm.get(0).action());
        assertParameterArn(DEFAULT_PARAMETER, ssm.get(0).resource());
    }

    @Test
    void ingestionRoleHasNoOtherSsmActionNorGetParametersStar() {
        for (Grant g : ingestionGrants(template)) {
            assertFalse(g.action().equals("*"), "wildcard action: " + g);
            assertFalse(g.allows("ssm:GetParameters"), "no ssm:GetParameters: " + g);
            assertFalse(g.allows("ssm:GetParametersByPath"), "no ssm:GetParametersByPath: " + g);
            assertFalse(g.allows("ssm:GetParameterHistory"), "no ssm:GetParameterHistory: " + g);
            assertFalse(g.allows("ssm:DescribeParameters"), "no ssm:DescribeParameters: " + g);
            if (g.isService("ssm")) {
                assertEquals("ssm:GetParameter", g.action(), "the only SSM action is GetParameter: " + g);
            }
        }
    }

    @Test
    void ingestionRoleHasNoKmsAction() {
        // The SecureString uses the AWS managed key aws/ssm, which needs no kms grant in the role.
        for (Grant g : ingestionGrants(template)) {
            assertFalse(g.isService("kms"), "no KMS action: " + g);
        }
    }

    @Test
    void aemetKeyReadIsTheReadAemetApiKeyStatement() {
        List<Map<?, ?>> statements =
                allowStatementsOf(template, roleIdOfFunction(template, ingestionFunctionId(template))).stream()
                        .filter(st -> "ReadAemetApiKey".equals(st.get("Sid")))
                        .toList();

        assertEquals(1, statements.size(), "expected one statement with Sid ReadAemetApiKey");
        assertEquals(
                List.of("ssm:GetParameter"),
                InfraFixtures.asList(statements.get(0).get("Action")));
        assertEquals(1, InfraFixtures.asList(statements.get(0).get("Resource")).size(), "one parameter ARN only");
    }

    @Test
    void ingestionLambdaStillHasNoVpc() {
        Map<String, Object> fn =
                props(template.findResources("AWS::Lambda::Function").get(ingestionFunctionId(template)));
        assertFalse(fn.containsKey("VpcConfig"), "SSM is reached without a VPC (no NAT, no endpoint)");
        template.resourceCountIs("AWS::EC2::VPCEndpoint", 0);
    }

    @Test
    void insightsAndStateMachineRolesGetNoSsmAccess() {
        String insightsRole = roleIdOfFunction(template, insightsFunctionId(template));
        String stateMachineRole = InfraFixtures.stateMachineRoleId(template);
        for (String role : List.of(insightsRole, stateMachineRole)) {
            assertTrue(
                    grantsOf(template, role).stream().noneMatch(g -> g.isService("ssm")),
                    role + " must not read the AEMET key");
        }
    }

    // ================================================================ parameter name validation

    @Test
    void absentParameterContextFallsBackToTheDefault() {
        assertEquals(DEFAULT_PARAMETER, LakehouseApp.aemetApiKeyParameter(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "   \t"})
    void blankParameterContextFallsBackToTheDefault(String value) {
        assertEquals(DEFAULT_PARAMETER, LakehouseApp.aemetApiKeyParameter(value));
    }

    @Test
    void blankParameterContextSynthesizesWithTheDefault() throws IOException {
        Template t = synthWithParameter("  ", "blank");

        assertEquals(DEFAULT_PARAMETER, environment(t, ingestionFunctionId(t)).get("AEMET_API_KEY_PARAMETER"));
        assertParameterArn(DEFAULT_PARAMETER, ssmGrants(t).get(0).resource());
    }

    @ParameterizedTest
    @ValueSource(strings = {"aemet-key", "/a/b", "/spain-energy-lakehouse/aemet-api-key", "/a_b.c-d/e"})
    void validParameterNamesAreAccepted(String value) {
        assertEquals(value, LakehouseApp.aemetApiKeyParameter(value));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "aemet key",
                "/spain-energy-lakehouse/aemet api key",
                "arn:aws:ssm:eu-west-1:123456789012:parameter/aemet-key",
                "arn:aws:ssm:eu-west-1:123456789012:parameter/spain-energy-lakehouse/aemet-api-key"
            })
    void invalidParameterNameIsRejected(String value) {
        assertThrows(IllegalArgumentException.class, () -> LakehouseApp.aemetApiKeyParameter(value));
    }

    // Parameter Store rules from the PutParameter API reference (added by the implementer in #35, beyond the
    // criteria): 1011 characters including the ARN prefix (capped at 900 here), 15 levels, a leading slash for a
    // hierarchy, no aws/ssm prefix.
    @Test
    void parameterNameAtTheLengthCapIsAcceptedAndOneMoreIsRejected() {
        String atCap = "a".repeat(LakehouseApp.MAX_PARAMETER_NAME_LENGTH);
        assertEquals(atCap, LakehouseApp.aemetApiKeyParameter(atCap));
        assertThrows(IllegalArgumentException.class, () -> LakehouseApp.aemetApiKeyParameter(atCap + "a"));
    }

    @Test
    void fifteenLevelsAreAcceptedAndSixteenRejected() {
        String fifteen = "/l".repeat(15);
        assertEquals(fifteen, LakehouseApp.aemetApiKeyParameter(fifteen));
        assertThrows(IllegalArgumentException.class, () -> LakehouseApp.aemetApiKeyParameter(fifteen + "/l"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "spain-energy-lakehouse/aemet-api-key", // hierarchy without a leading slash
                "/aws/aemet-key",
                "/AWSaemet",
                "ssm-aemet-key",
                "/a//b", // empty level
                "/a/b/", // trailing slash
                "/",
                "/a/b$c"
            })
    void parameterStoreNameRulesAreEnforced(String value) {
        assertThrows(IllegalArgumentException.class, () -> LakehouseApp.aemetApiKeyParameter(value));
    }

    @Test
    void parameterNameWithASpaceFailsSynth() {
        assertThrows(IllegalArgumentException.class, () -> synthWithParameter("aemet key", "space"));
    }

    @Test
    void parameterNameThatIsAnArnFailsSynth() {
        assertThrows(
                IllegalArgumentException.class,
                () -> synthWithParameter("arn:aws:ssm:eu-west-1:123456789012:parameter/aemet-key", "arn"));
    }

    @Test
    void parameterNameOverTheLengthCapFailsSynth() {
        assertThrows(
                IllegalArgumentException.class,
                () -> synthWithParameter("a".repeat(LakehouseApp.MAX_PARAMETER_NAME_LENGTH + 1), "too-long"));
    }

    // ================================================================ ARN shape

    @Test
    void nameWithoutLeadingSlashGivesParameterSlashName() throws IOException {
        Template t = synthWithParameter("aemet-key", "no-slash");

        assertEquals("aemet-key", environment(t, ingestionFunctionId(t)).get("AEMET_API_KEY_PARAMETER"));
        assertParameterArn("aemet-key", ssmGrants(t).get(0).resource());
        assertTrue(ssmGrants(t).get(0).resource().endsWith(":parameter/aemet-key"));
    }

    @Test
    void nameWithLeadingSlashGivesNoDoubleSlash() throws IOException {
        Template t = synthWithParameter("/a/b", "slash");

        assertEquals("/a/b", environment(t, ingestionFunctionId(t)).get("AEMET_API_KEY_PARAMETER"));
        String resource = ssmGrants(t).get(0).resource();
        assertTrue(resource.endsWith(":parameter/a/b"), resource);
        assertParameterArn("/a/b", resource);
    }

    @Test
    void defaultNameGivesParameterArnWithoutDoubleSlash() {
        String resource = ssmGrants(template).get(0).resource();
        assertTrue(resource.endsWith(":parameter/spain-energy-lakehouse/aemet-api-key"), resource);
        assertParameterArn(DEFAULT_PARAMETER, resource);
    }
}
