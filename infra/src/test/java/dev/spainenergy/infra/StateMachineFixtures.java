package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.render;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import software.amazon.awscdk.assertions.Template;

/**
 * Helpers to read the state machine of the {@code Lakehouse} stack as parsed Amazon States Language.
 *
 * <p>CDK renders {@code DefinitionString} as an {@code Fn::Join}; the parts are concatenated and every token is
 * replaced with the same placeholder {@link InfraFixtures#render} uses ({@code Ref X} -> {@code ${X}},
 * {@code GetAtt X.Arn} -> {@code ${X.Arn}}), so the ingestion Lambda appears as {@code ${<fnId>.Arn}}.
 */
final class StateMachineFixtures {

    private static final ObjectMapper JSON = new ObjectMapper();

    private StateMachineFixtures() {}

    static String stateMachineId(Template template) {
        return onlyLogicalId(template, "AWS::StepFunctions::StateMachine");
    }

    static Map<String, Object> stateMachineProps(Template template) {
        return props(template.findResources("AWS::StepFunctions::StateMachine").get(stateMachineId(template)));
    }

    /** The parsed ASL of the only state machine in the template. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> definition(Template template) {
        Map<String, Object> p = stateMachineProps(template);
        Object inline = p.get("Definition");
        if (inline instanceof Map<?, ?> m && !p.containsKey("DefinitionString")) {
            return (Map<String, Object>) parse(render(JSON.valueToTree(m).toString()));
        }
        Object definitionString = p.get("DefinitionString");
        assertNotNull(definitionString, "the state machine must have a DefinitionString");
        String json = render(definitionString);
        Object substitutions = p.get("DefinitionSubstitutions");
        if (substitutions instanceof Map<?, ?> subs) {
            for (Map.Entry<?, ?> e : subs.entrySet()) {
                json = json.replace("${" + e.getKey() + "}", render(e.getValue()));
            }
        }
        return (Map<String, Object>) parse(json);
    }

    private static Object parse(String json) {
        try {
            return JSON.readValue(json, Object.class);
        } catch (IOException e) {
            throw new UncheckedIOException("state machine definition is not valid JSON after rendering: " + json, e);
        }
    }

    /** Every state of the machine, depth first, including Map processors and Parallel branches. */
    static Map<String, Map<String, Object>> allStates(Map<String, Object> machine) {
        Map<String, Map<String, Object>> found = new LinkedHashMap<>();
        collect(machine, found);
        return found;
    }

    @SuppressWarnings("unchecked")
    private static void collect(Map<String, Object> machine, Map<String, Map<String, Object>> found) {
        Map<String, Object> states = (Map<String, Object>) machine.getOrDefault("States", Map.of());
        states.forEach((name, s) -> {
            Map<String, Object> state = (Map<String, Object>) s;
            found.put(name, state);
            Object processor = state.containsKey("ItemProcessor") ? state.get("ItemProcessor") : state.get("Iterator");
            if (processor instanceof Map<?, ?> p) {
                collect((Map<String, Object>) p, found);
            }
            for (Object branch : InfraFixtures.asList(state.get("Branches"))) {
                collect((Map<String, Object>) branch, found);
            }
        });
    }

    static List<Map<String, Object>> statesOfType(Map<String, Object> machine, String type) {
        return allStates(machine).values().stream()
                .filter(s -> type.equals(s.get("Type")))
                .toList();
    }

    /**
     * The only per-day (REE) Task that invokes the ingestion Lambda (directly or through {@code lambda:invoke}): the
     * one inside a Map processor. Since #35 the same Lambda is also invoked once after the Map by
     * {@code IngestWeather} (see {@link #topLevelState}).
     */
    static Map<String, Object> onlyIngestionTask(Map<String, Object> machine, String ingestionFunctionArn) {
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (Map<String, Object> task : statesInsideMaps(machine)) {
            if (!"Task".equals(task.get("Type"))) {
                continue;
            }
            if (invokesFunction(task, ingestionFunctionArn)) {
                tasks.add(task);
            }
        }
        assertEquals(1, tasks.size(), "expected exactly one Task invoking " + ingestionFunctionArn + ": " + tasks);
        return tasks.get(0);
    }

    /** Every state inside a Map processor (at any depth). */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> statesInsideMaps(Map<String, Object> machine) {
        List<Map<String, Object>> inside = new ArrayList<>();
        for (Map<String, Object> map : statesOfType(machine, "Map")) {
            Object processor = map.containsKey("ItemProcessor") ? map.get("ItemProcessor") : map.get("Iterator");
            if (processor instanceof Map<?, ?> p) {
                inside.addAll(allStates((Map<String, Object>) p).values());
            }
        }
        return inside;
    }

    /** A state of the top-level {@code States} (not inside a Map), or null. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> topLevelState(Map<String, Object> machine, String name) {
        Map<String, Object> states = (Map<String, Object>) machine.getOrDefault("States", Map.of());
        return (Map<String, Object>) states.get(name);
    }

    static boolean invokesFunction(Map<String, Object> task, String functionArn) {
        String resource = String.valueOf(task.get("Resource"));
        if (resource.equals(functionArn) || resource.startsWith(functionArn + ":")) {
            return true;
        }
        Object parameters = task.get("Parameters");
        return resource.endsWith(":states:::lambda:invoke")
                && parameters instanceof Map<?, ?> p
                && String.valueOf(p.get("FunctionName")).startsWith(functionArn);
    }

    /** True if {@code value} appears anywhere in a JSON tree (as a map value or list element). */
    static boolean deepContains(Object tree, Object value) {
        if (value == null ? tree == null : value.equals(tree)) {
            return true;
        }
        if (tree instanceof Map<?, ?> m) {
            return m.values().stream().anyMatch(v -> deepContains(v, value));
        }
        if (tree instanceof List<?> l) {
            return l.stream().anyMatch(v -> deepContains(v, value));
        }
        return false;
    }
}
