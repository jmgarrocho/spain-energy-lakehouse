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
        Path jar = dir.resolve("ingestion-dummy.jar");
        try (OutputStream out = Files.newOutputStream(jar);
                ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("placeholder.txt"));
            zip.write("dummy".getBytes());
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
        return LakehouseApp.build(appWithAlertEmail(), dummyJar(tempDir));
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

        List<Grant> grants = new ArrayList<>();
        for (Object s : statements) {
            Map<?, ?> st = (Map<?, ?>) s;
            if (!"Allow".equals(st.get("Effect"))) {
                continue;
            }
            for (Object action : asList(st.get("Action"))) {
                for (Object resource : asList(st.get("Resource"))) {
                    grants.add(new Grant(String.valueOf(action), render(resource)));
                }
            }
        }
        return grants;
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
