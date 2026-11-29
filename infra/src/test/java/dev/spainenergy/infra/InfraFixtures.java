package dev.spainenergy.infra;

import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import software.amazon.awscdk.App;
import software.amazon.awscdk.assertions.Template;

/** Shared helpers for the CDK template tests. Plain JUnit, no mocking. */
final class InfraFixtures {

    static final String ALERT_EMAIL = "alerts@example.com";

    private InfraFixtures() {}

    /** A tiny but valid zip, so the tests do not depend on the ingestion build. */
    static Path dummyJar(Path dir) throws IOException {
        return zip(dir.resolve("ingestion-dummy.jar"), "placeholder.txt", "dummy");
    }

    /**
     * A tiny valid jar standing in for the shaded {@code spark-jobs-<version>-all.jar} (#10). Its content differs
     * from {@link #dummyJar} so the two CDK assets get different hashes (and object keys).
     */
    static Path dummySparkJar(Path dir) throws IOException {
        return zip(dir.resolve("spark-jobs-dummy-all.jar"), "dev/spainenergy/sparkjobs/placeholder.txt", "spark");
    }

    /**
     * A tiny valid jar standing in for the shaded {@code insights-<version>.jar} (#26). Its content differs from the
     * other dummies so its Lambda asset gets its own hash.
     */
    static Path dummyInsightsJar(Path dir) throws IOException {
        return zip(dir.resolve("insights-dummy.jar"), "dev/spainenergy/insights/placeholder.txt", "insights");
    }

    private static Path zip(Path jar, String entry, String content) throws IOException {
        try (OutputStream out = Files.newOutputStream(jar);
                ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry(entry));
            zip.write(content.getBytes());
            zip.closeEntry();
        }
        return jar;
    }

    /**
     * An app with the feature flags of {@code cdk.json} (the CLI passes them on synth; a test App does not) plus
     * {@code alertEmail}, so the tests check the same template that gets deployed.
     */
    static App appWithAlertEmail() {
        return appWithContext(Map.of("alertEmail", ALERT_EMAIL));
    }

    static App appWithContext(Map<String, Object> extra) {
        Map<String, Object> context = new HashMap<>(cdkJsonContext());
        context.putAll(extra);
        return App.Builder.create().context(context).build();
    }

    /** The {@code context} of {@code infra/cdk.json} (Surefire runs in {@code infra/}). */
    @SuppressWarnings("unchecked")
    static Map<String, Object> cdkJsonContext() {
        try {
            Map<String, Object> cdkJson =
                    new ObjectMapper().readValue(Path.of("cdk.json").toFile(), Map.class);
            return (Map<String, Object>) cdkJson.getOrDefault("context", Map.of());
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read infra/cdk.json", e);
        }
    }

    static LakehouseApp.Stacks synth(Path tempDir) throws IOException {
        return synth(appWithAlertEmail(), tempDir);
    }

    /** Synthesizes the app with the three dummy jars written to {@code dir}. */
    static LakehouseApp.Stacks synth(App app, Path dir) throws IOException {
        return LakehouseApp.build(app, dummyJar(dir), dummySparkJar(dir), dummyInsightsJar(dir));
    }

    // ---------------------------------------------------------------- template navigation

    @SuppressWarnings("unchecked")
    static Map<String, Object> props(Map<String, Object> resource) {
        Object p = resource.get("Properties");
        return p == null ? Map.of() : (Map<String, Object>) p;
    }

    /** Logical id of the only resource of a type in the template. */
    static String onlyLogicalId(Template template, String type) {
        Map<String, Map<String, Object>> found = template.findResources(type);
        assertEquals(1, found.size(), "expected exactly one " + type + " but found " + found.keySet());
        return found.keySet().iterator().next();
    }

    /** Logical id of the ingestion Lambda: the only function whose handler is the IngestionHandler. */
    static String ingestionFunctionId(Template template) {
        List<String> ids = new ArrayList<>();
        template.findResources("AWS::Lambda::Function").forEach((id, res) -> {
            if (String.valueOf(props(res).get("Handler")).contains("IngestionHandler")) {
                ids.add(id);
            }
        });
        assertEquals(1, ids.size(), "expected exactly one IngestionHandler Lambda but found " + ids);
        return ids.get(0);
    }

    /** Logical id of the insights Lambda (#26): the only function whose handler is the InsightsHandler. */
    static String insightsFunctionId(Template template) {
        List<String> ids = new ArrayList<>();
        template.findResources("AWS::Lambda::Function").forEach((id, res) -> {
            if (String.valueOf(props(res).get("Handler")).contains("InsightsHandler")) {
                ids.add(id);
            }
        });
        assertEquals(1, ids.size(), "expected exactly one InsightsHandler Lambda but found " + ids);
        return ids.get(0);
    }

    /** Logical id of the role referenced by a Lambda's {@code Role: {Fn::GetAtt: [role, Arn]}}. */
    static String roleIdOfFunction(Template template, String functionId) {
        Object role = props(template.findResources("AWS::Lambda::Function").get(functionId))
                .get("Role");
        String rendered = render(role);
        assertEquals(
                true, rendered.startsWith("${") && rendered.endsWith(".Arn}"), "role must be a GetAtt: " + rendered);
        return rendered.substring(2, rendered.length() - ".Arn}".length());
    }

    /**
     * Renders a CloudFormation value with intrinsics into a readable string:
     * {@code Ref X} -> {@code ${X}}, {@code GetAtt X.Arn} -> {@code ${X.Arn}}, {@code Fn::Join} is concatenated.
     */
    static String render(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Map<?, ?> m) {
            if (m.containsKey("Ref")) {
                return "${" + m.get("Ref") + "}";
            }
            if (m.containsKey("Fn::GetAtt")) {
                List<?> parts = (List<?>) m.get("Fn::GetAtt");
                return "${" + parts.get(0) + "." + parts.get(1) + "}";
            }
            if (m.containsKey("Fn::Join")) {
                List<?> join = (List<?>) m.get("Fn::Join");
                String separator = (String) join.get(0);
                return ((List<?>) join.get(1))
                        .stream().map(InfraFixtures::render).collect(joining(separator));
            }
            if (m.containsKey("Fn::Sub")) {
                Object sub = m.get("Fn::Sub");
                return sub instanceof List<?> l ? String.valueOf(l.get(0)) : String.valueOf(sub);
            }
        }
        return String.valueOf(value);
    }

    // ---------------------------------------------------------------- IAM

    /** One (action, resource) pair from an Allow statement attached to a role. */
    record Grant(String action, String resource) {

        /** True if this granted action (which may contain IAM wildcards) covers the wanted action. */
        boolean allows(String wantedAction) {
            String regex = Pattern.quote(action).replace("*", "\\E.*\\Q").replace("?", "\\E.\\Q");
            return Pattern.compile(regex, Pattern.CASE_INSENSITIVE)
                    .matcher(wantedAction)
                    .matches();
        }

        boolean isService(String prefix) {
            return action.toLowerCase().startsWith(prefix + ":") || action.equals("*");
        }
    }

    /** All Allow grants of a role, from AWS::IAM::Policy resources attached to it and its inline policies. */
    static List<Grant> grantsOf(Template template, String roleId) {
        List<Grant> grants = new ArrayList<>();
        for (Map<?, ?> st : allowStatementsOf(template, roleId)) {
            for (Object action : asList(st.get("Action"))) {
                for (Object resource : asList(st.get("Resource"))) {
                    grants.add(new Grant(String.valueOf(action), render(resource)));
                }
            }
        }
        return grants;
    }

    /** The raw Allow statements of a role (with their {@code Condition}), same sources as {@link #grantsOf}. */
    static List<Map<?, ?>> allowStatementsOf(Template template, String roleId) {
        List<Object> statements = new ArrayList<>();
        String roleRef = "${" + roleId + "}";
        template.findResources("AWS::IAM::Policy").forEach((id, res) -> {
            Map<String, Object> p = props(res);
            List<?> roles = (List<?>) p.getOrDefault("Roles", List.of());
            if (roles.stream().map(InfraFixtures::render).anyMatch(roleRef::equals)) {
                statements.addAll(statementsOf(p.get("PolicyDocument")));
            }
        });
        Map<String, Object> role = template.findResources("AWS::IAM::Role").get(roleId);
        List<?> inline = (List<?>) props(role).getOrDefault("Policies", List.of());
        for (Object policy : inline) {
            statements.addAll(statementsOf(((Map<?, ?>) policy).get("PolicyDocument")));
        }

        List<Map<?, ?>> allows = new ArrayList<>();
        for (Object s : statements) {
            Map<?, ?> st = (Map<?, ?>) s;
            if ("Allow".equals(st.get("Effect"))) {
                allows.add(st);
            }
        }
        return allows;
    }

    /** Logical id of the Spark job role: the only role trusted by EMR Serverless. */
    static String sparkRoleId(Template template) {
        List<String> ids = new ArrayList<>();
        template.findResources("AWS::IAM::Role").forEach((id, role) -> {
            if (String.valueOf(props(role).get("AssumeRolePolicyDocument")).contains("emr-serverless.amazonaws.com")) {
                ids.add(id);
            }
        });
        assertEquals(1, ids.size(), "expected exactly one role trusted by EMR Serverless, found " + ids);
        return ids.get(0);
    }

    /** Bucket name of the Spark jar asset (the CDK staging bucket), rendered like the template values. */
    static String sparkJarBucket(LakehouseStack stack) {
        return render(stack.resolve(stack.sparkJobs().jar().getS3BucketName()));
    }

    /** Object key of the Spark jar asset ({@code <hash>.jar}). */
    static String sparkJarKey(LakehouseStack stack) {
        return render(stack.resolve(stack.sparkJobs().jar().getS3ObjectKey()));
    }

    /** True if a rendered IAM resource is the Spark jar object ({@code arn:<partition>:s3:::<bucket>/<key>}). */
    static boolean isSparkJarObject(LakehouseStack stack, String resource) {
        return resource.startsWith("arn:")
                && resource.endsWith(":s3:::" + sparkJarBucket(stack) + "/" + sparkJarKey(stack));
    }

    /** Logical id of the state machine role ({@code RoleArn: {Fn::GetAtt: [role, Arn]}}). */
    static String stateMachineRoleId(Template template) {
        String rendered =
                render(StateMachineFixtures.stateMachineProps(template).get("RoleArn"));
        assertEquals(
                true, rendered.startsWith("${") && rendered.endsWith(".Arn}"), "role must be a GetAtt: " + rendered);
        return rendered.substring(2, rendered.length() - ".Arn}".length());
    }

    private static List<?> statementsOf(Object policyDocument) {
        if (!(policyDocument instanceof Map<?, ?> doc)) {
            return List.of();
        }
        return asList(doc.get("Statement"));
    }

    static List<?> asList(Object value) {
        if (value == null) {
            return List.of();
        }
        return value instanceof List<?> l ? l : List.of(value);
    }
}
