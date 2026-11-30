package dev.spainenergy.infra;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A minimal, test-only interpreter of the JSONPath flavour of Amazon States Language, so tests can check what a
 * synthesized state machine <em>does</em> with an input without deploying it.
 *
 * <p>It follows the ASL spec (https://states-language.net/spec.html) for only what {@code DailyPipeline} uses
 * (trimmed on purpose, decided in #9): Pass, Task, Choice, inline Map, Succeed, Fail; Parameters / ItemSelector,
 * ResultPath, OutputPath; Retry (first matching retrier, MaxAttempts, exponential backoff); the intrinsics
 * {@code States.JsonMerge}, {@code States.StringToJson}, {@code States.ArrayLength}, {@code States.Array} and
 * {@code States.Format} (the last two added in #10 for the EMR Serverless job arguments). Like Step Functions, a
 * missing path fails with {@code States.Runtime}, which no retrier handles. Any other field or construct fails
 * loudly with an {@link AssertionError}: extend the simulator when the pipeline grows.
 *
 * <p>It only checks the definition against this reading of the spec; whether the real service evaluates the
 * intrinsics the same way is checked once after the first deploy (see infra/CLAUDE.md).
 *
 * <p>It runs two kinds of Task, each answered by a hand-written fake: the ingestion Lambda (by ARN, payload response
 * only) and, since #10, the EMR Serverless job run ({@code arn:<partition>:states:::emr-serverless:startJobRun.sync}),
 * whose outcome the test injects: the fake returns the finished job run, or throws {@link JobRunFailure} with the
 * error Step Functions would report (a failed, cancelled or timed-out run). Maps run their items sequentially and in
 * order.
 *
 * <p>Since #26 it runs more than one Lambda: besides the ingestion fake, a test registers a fake per function ARN
 * with {@link #withLambda}. A Lambda Task is either the function ARN itself (payload response only) or
 * {@code arn:<partition>:states:::lambda:invoke} with {@code FunctionName} and {@code Payload} (the result is then
 * wrapped in {@code {"Payload": ..., "StatusCode": 200}}, as the optimized integration returns it). A Task on an
 * unregistered function fails loudly.
 */
final class AslSimulator {

    /** A fake Lambda handler: returns the function result or throws {@link LambdaFailure}. */
    @FunctionalInterface
    interface FakeLambda {
        Object handle(Object payload);
    }

    /** A function error, as the Lambda runtime reports it: {@code errorType} is the exception class name. */
    static final class LambdaFailure extends RuntimeException {
        final String errorType;

        LambdaFailure(String errorType) {
            super(errorType);
            this.errorType = errorType;
        }
    }

    /**
     * A fake EMR Serverless {@code startJobRun.sync}: receives the effective {@code Parameters} (ApplicationId,
     * ExecutionRoleArn, JobDriver, ...) and returns the finished job run, or throws {@link JobRunFailure}.
     */
    @FunctionalInterface
    interface FakeEmrServerless {
        Object startJobRunSync(Map<String, Object> parameters);

        /** Every job run succeeds. */
        FakeEmrServerless ALWAYS_SUCCEEDS = parameters -> json("JobRunId", "00fake", "State", "SUCCESS");
    }

    /** A job run that did not end in SUCCESS, as the {@code .sync} integration reports it to the state machine. */
    static final class JobRunFailure extends RuntimeException {
        final String error;

        JobRunFailure(String error) {
            super(error);
            this.error = error;
        }
    }

    /** A Step Functions error (the {@code Error} / {@code Cause} pair). */
    static final class StatesError extends RuntimeException {
        final String error;

        StatesError(String error, String cause) {
            super(error + ": " + cause);
            this.error = error;
        }
    }

    record Visit(int seq, String state, String type, Integer mapIndex, Object effectiveInput) {}

    /** One invocation attempt of a Lambda: {@code functionArn} as rendered in the definition. */
    record LambdaCall(int seq, Integer mapIndex, Object payload, String functionArn) {}

    /** One {@code startJobRun.sync} attempt: the state that started it and its effective Parameters. */
    record JobRunCall(int seq, Integer mapIndex, String state, Map<String, Object> parameters) {}

    record RetryEvent(String state, String error, double delaySeconds) {}

    record Outcome(
            String status,
            String error,
            Object output,
            List<Visit> visits,
            List<LambdaCall> lambdaCalls,
            List<JobRunCall> jobRuns,
            List<RetryEvent> retries,
            List<LambdaCall> allLambdaCalls) {

        boolean succeeded() {
            return "SUCCEEDED".equals(status);
        }

        List<Object> payloads() {
            return lambdaCalls.stream().map(LambdaCall::payload).toList();
        }

        /**
         * Ingestion attempts made outside any Map iteration (since #35: {@code IngestWeather}, the AEMET call that
         * runs once per execution after {@code EachDay}), in order.
         */
        List<LambdaCall> ingestionCallsOutsideMap(String ingestionFunctionArn) {
            return allLambdaCalls.stream()
                    .filter(c -> c.functionArn().equals(ingestionFunctionArn) && c.mapIndex() == null)
                    .toList();
        }

        /** Invocation attempts of one function (any registered one), in order. */
        List<LambdaCall> callsTo(String functionArn) {
            return allLambdaCalls.stream()
                    .filter(c -> c.functionArn().equals(functionArn))
                    .toList();
        }
    }

    private static final Object MISSING = new Object();
    private static final int MAX_TRANSITIONS = 1_000;

    private final Map<String, Object> definition;
    private final String ingestionFunctionArn;
    private final FakeLambda lambda;
    private final FakeEmrServerless emr;
    private final Map<String, FakeLambda> otherLambdas = new LinkedHashMap<>();

    private int seq;
    private int transitions;
    private List<Visit> visits;
    private List<LambdaCall> calls;
    private List<LambdaCall> allCalls;
    private List<JobRunCall> jobRuns;
    private List<RetryEvent> retries;

    AslSimulator(Map<String, Object> definition, String ingestionFunctionArn, FakeLambda lambda) {
        this(definition, ingestionFunctionArn, lambda, FakeEmrServerless.ALWAYS_SUCCEEDS);
    }

    AslSimulator(
            Map<String, Object> definition, String ingestionFunctionArn, FakeLambda lambda, FakeEmrServerless emr) {
        this.definition = definition;
        this.ingestionFunctionArn = ingestionFunctionArn;
        this.lambda = lambda;
        this.emr = emr;
    }

    /** Registers a fake for another Lambda, by its ARN as rendered in the definition ({@code ${<fnId>.Arn}}). */
    AslSimulator withLambda(String functionArn, FakeLambda fake) {
        if (functionArn.equals(ingestionFunctionArn)) {
            throw new IllegalArgumentException("the ingestion fake is set in the constructor");
        }
        otherLambdas.put(functionArn, fake);
        return this;
    }

    /** True for the EMR Serverless run-a-job (.sync) integration, with a literal or tokenized partition. */
    static boolean isStartJobRunSync(Object resource) {
        String r = String.valueOf(resource);
        return r.startsWith("arn:") && r.endsWith(":states:::emr-serverless:startJobRun.sync");
    }

    Outcome run(Object input) {
        seq = 0;
        transitions = 0;
        visits = new ArrayList<>();
        calls = new ArrayList<>();
        allCalls = new ArrayList<>();
        jobRuns = new ArrayList<>();
        retries = new ArrayList<>();
        if ("JSONata".equals(definition.get("QueryLanguage"))) {
            throw new AssertionError("AslSimulator supports JSONPath only, the definition uses JSONata");
        }
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("Execution", new LinkedHashMap<>(Map.of("Input", copy(input), "Name", "test-execution")));
        try {
            Object output = runMachine(definition, copy(input), context);
            return new Outcome("SUCCEEDED", null, output, visits, calls, jobRuns, retries, allCalls);
        } catch (StatesError e) {
            return new Outcome("FAILED", e.error, null, visits, calls, jobRuns, retries, allCalls);
        }
    }

    // ---------------------------------------------------------------- machine and states

    @SuppressWarnings("unchecked")
    private Object runMachine(Map<String, Object> machine, Object input, Map<String, Object> context) {
        Map<String, Object> states = (Map<String, Object>) machine.get("States");
        String name = (String) machine.get("StartAt");
        Object data = input;
        while (true) {
            if (++transitions > MAX_TRANSITIONS) {
                throw new AssertionError("more than " + MAX_TRANSITIONS + " transitions: infinite loop?");
            }
            Map<String, Object> state = (Map<String, Object>) states.get(name);
            if (state == null) {
                throw new AssertionError("transition to unknown state " + name);
            }
            requireSupportedFields(name, state);
            Step step = runState(name, state, data, context);
            if (step.next == null) {
                return step.output;
            }
            data = step.output;
            name = step.next;
        }
    }

    private record Step(Object output, String next) {}

    private static final Map<String, Set<String>> SUPPORTED_FIELDS = Map.of(
            "Pass",
            Set.of("Type", "Comment", "Parameters", "ResultPath", "OutputPath", "Next", "End"),
            "Task",
            Set.of("Type", "Comment", "Resource", "Parameters", "ResultSelector", "ResultPath", "Retry", "Next", "End"),
            "Map",
            Set.of(
                    "Type",
                    "Comment",
                    "ItemsPath",
                    "ItemSelector",
                    "ItemProcessor",
                    "MaxConcurrency",
                    "ResultPath",
                    "Retry",
                    "Next",
                    "End"),
            "Choice",
            Set.of("Type", "Comment", "Choices", "Default"),
            "Succeed",
            Set.of("Type", "Comment"),
            "Fail",
            Set.of("Type", "Comment", "Error", "Cause"));

    private static void requireSupportedFields(String name, Map<String, Object> state) {
        Set<String> supported = SUPPORTED_FIELDS.get(String.valueOf(state.get("Type")));
        if (supported == null) {
            throw new AssertionError("unsupported state type " + state.get("Type") + " in " + name);
        }
        for (String field : state.keySet()) {
            if (!supported.contains(field)) {
                throw new AssertionError("unsupported field " + field + " in " + state.get("Type") + " " + name);
            }
        }
    }

    private Step runState(String name, Map<String, Object> state, Object raw, Map<String, Object> context) {
        String type = String.valueOf(state.get("Type"));
        switch (type) {
            case "Pass": {
                Object effective =
                        state.containsKey("Parameters") ? template(state.get("Parameters"), raw, context) : raw;
                visit(name, type, context, effective);
                Object result = effective;
                return new Step(
                        outputPath(state, resultPath(state.get("ResultPath"), state, raw, result)), next(state));
            }
            case "Choice": {
                Object in = raw;
                visit(name, type, context, in);
                String chosen = null;
                for (Object rule : InfraFixtures.asList(state.get("Choices"))) {
                    if (evaluate(asMap(rule), in, context)) {
                        chosen = (String) asMap(rule).get("Next");
                        break;
                    }
                }
                if (chosen == null) {
                    chosen = (String) state.get("Default");
                }
                if (chosen == null) {
                    throw new StatesError("States.NoChoiceMatched", name);
                }
                return new Step(outputPath(state, in), chosen);
            }
            case "Succeed": {
                visit(name, type, context, raw);
                return new Step(raw, null);
            }
            case "Fail": {
                visit(name, type, context, raw);
                throw new StatesError(
                        String.valueOf(state.getOrDefault("Error", "States.Fail")), String.valueOf(state.get("Cause")));
            }
            case "Task":
            case "Map":
                return withRetry(name, state, raw, context);
            default:
                throw new AssertionError("unsupported state type " + type + " in " + name);
        }
    }

    private Step withRetry(String name, Map<String, Object> state, Object raw, Map<String, Object> context) {
        List<?> retriers = InfraFixtures.asList(state.get("Retry"));
        int[] attempts = new int[retriers.size()];
        while (true) {
            try {
                return new Step(execute(name, state, raw, context), next(state));
            } catch (StatesError e) {
                if ("States.Runtime".equals(e.error)) {
                    throw e; // never retried
                }
                int i = firstMatching(retriers, e.error);
                if (i >= 0) {
                    Map<String, Object> retrier = asMap(retriers.get(i));
                    if (!Set.of("ErrorEquals", "IntervalSeconds", "MaxAttempts", "BackoffRate")
                            .containsAll(retrier.keySet())) {
                        throw new AssertionError("unsupported Retry field in " + name + ": " + retrier.keySet());
                    }
                    int max = number(retrier.get("MaxAttempts"), 3).intValue();
                    if (attempts[i] < max) {
                        double interval =
                                number(retrier.get("IntervalSeconds"), 1).doubleValue();
                        double rate = number(retrier.get("BackoffRate"), 2).doubleValue();
                        double delay = interval * Math.pow(rate, attempts[i]);
                        attempts[i]++;
                        retries.add(new RetryEvent(name, e.error, delay));
                        continue;
                    }
                }
                // no retrier matches, or the first matching one is exhausted (no Catch in this pipeline)
                throw e;
            }
        }
    }

    /** Index of the first retrier whose ErrorEquals matches (ASL uses only that one), or -1. */
    static int firstMatching(List<?> retriers, String error) {
        for (int i = 0; i < retriers.size(); i++) {
            if (matches(((Map<?, ?>) retriers.get(i)).get("ErrorEquals"), error)) {
                return i;
            }
        }
        return -1;
    }

    static boolean matches(Object errorEquals, String error) {
        for (Object e : InfraFixtures.asList(errorEquals)) {
            String name = String.valueOf(e);
            if (name.equals(error)
                    || name.equals("States.ALL")
                    || (name.equals("States.TaskFailed") && !error.equals("States.Timeout"))) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private Object execute(String name, Map<String, Object> state, Object raw, Map<String, Object> context) {
        String type = (String) state.get("Type");
        Object in = raw;
        Object result;
        switch (type) {
            case "Task": {
                Object effective =
                        state.containsKey("Parameters") ? template(state.get("Parameters"), in, context) : in;
                visit(name, type, context, effective);
                result = invokeTask(name, state, effective, context);
                if (state.containsKey("ResultSelector")) {
                    result = template(state.get("ResultSelector"), result, context);
                }
                break;
            }
            case "Map": {
                visit(name, type, context, in);
                Object items = state.containsKey("ItemsPath") ? readOrFail(in, (String) state.get("ItemsPath")) : in;
                if (!(items instanceof List<?> list)) {
                    throw new StatesError("States.Runtime", "ItemsPath of " + name + " is not an array: " + items);
                }
                Object processor = state.get("ItemProcessor");
                Object selector = state.get("ItemSelector");
                List<Object> results = new ArrayList<>();
                for (int i = 0; i < list.size(); i++) {
                    Map<String, Object> itemContext = new LinkedHashMap<>(context);
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("Index", i);
                    item.put("Value", copy(list.get(i)));
                    itemContext.put("Map", Map.of("Item", item));
                    Object itemInput = selector != null ? template(selector, in, itemContext) : copy(list.get(i));
                    results.add(runMachine((Map<String, Object>) processor, itemInput, itemContext));
                }
                result = results;
                break;
            }
            default:
                throw new AssertionError(type);
        }
        return outputPath(state, resultPath(state.get("ResultPath"), state, raw, result));
    }

    private Object invokeTask(String name, Map<String, Object> state, Object effective, Map<String, Object> context) {
        String resource = String.valueOf(state.get("Resource"));
        if (resource.startsWith("arn:") && resource.endsWith(":states:::lambda:invoke")) {
            Map<String, Object> p = asMap(effective);
            String target = lambdaArn(String.valueOf(p.get("FunctionName")));
            if (target == null) {
                throw new AssertionError("no fake Lambda registered for " + p.get("FunctionName") + " in " + name);
            }
            Object type = p.get("InvocationType");
            if (type != null && !"RequestResponse".equals(type)) {
                throw new AssertionError("unsupported InvocationType " + type + " in " + name);
            }
            Object payload = p.containsKey("Payload") ? p.get("Payload") : new LinkedHashMap<>();
            Object response = callLambda(target, payload, context);
            Map<String, Object> wrapped = new LinkedHashMap<>();
            wrapped.put("ExecutedVersion", "$LATEST");
            wrapped.put("Payload", response);
            wrapped.put("StatusCode", 200);
            return wrapped;
        }
        String target = lambdaArn(resource);
        if (target != null) {
            return callLambda(target, effective, context);
        }
        if (isStartJobRunSync(resource)) {
            return startJobRun(name, effective, context);
        }
        throw new AssertionError("unsupported Task resource " + resource);
    }

    /** The registered function ARN a resource or FunctionName refers to (also {@code <arn>:<qualifier>}), or null. */
    private String lambdaArn(String reference) {
        List<String> known = new ArrayList<>();
        known.add(ingestionFunctionArn);
        known.addAll(otherLambdas.keySet());
        for (String arn : known) {
            if (reference.equals(arn) || reference.startsWith(arn + ":")) {
                return arn;
            }
        }
        return null;
    }

    private Object startJobRun(String name, Object parameters, Map<String, Object> context) {
        Map<String, Object> p = asMap(copy(parameters));
        jobRuns.add(new JobRunCall(seq++, mapIndex(context), name, p));
        try {
            return copy(emr.startJobRunSync(asMap(copy(p))));
        } catch (JobRunFailure f) {
            throw new StatesError(f.error, "job run did not succeed");
        }
    }

    private Object callLambda(String functionArn, Object payload, Map<String, Object> context) {
        LambdaCall call = new LambdaCall(seq++, mapIndex(context), copy(payload), functionArn);
        allCalls.add(call);
        boolean ingestion = functionArn.equals(ingestionFunctionArn);
        if (ingestion && call.mapIndex() != null) {
            // lambdaCalls() keeps its pre-#35 meaning: the per-day (REE) ingestion attempts inside the Map. Since
            // #35 the ingestion Lambda is also invoked once after the Map (IngestWeather): see callsTo /
            // ingestionCallsOutsideMap.
            calls.add(call);
        }
        FakeLambda fake = ingestion ? lambda : otherLambdas.get(functionArn);
        try {
            return copy(fake.handle(copy(payload)));
        } catch (LambdaFailure f) {
            throw new StatesError(f.errorType, "{\"errorType\":\"" + f.errorType + "\"}");
        }
    }

    private void visit(String name, String type, Map<String, Object> context, Object effectiveInput) {
        visits.add(new Visit(seq++, name, type, mapIndex(context), copy(effectiveInput)));
    }

    private static Integer mapIndex(Map<String, Object> context) {
        Object map = context.get("Map");
        if (map instanceof Map<?, ?> m && m.get("Item") instanceof Map<?, ?> item) {
            return (Integer) item.get("Index");
        }
        return null;
    }

    private static String next(Map<String, Object> state) {
        if (Boolean.TRUE.equals(state.get("End"))) {
            return null;
        }
        Object next = state.get("Next");
        if (next == null) {
            throw new AssertionError("state has neither Next nor End: " + state);
        }
        return (String) next;
    }

    // ---------------------------------------------------------------- paths

    private static Object outputPath(Map<String, Object> state, Object out) {
        if (!state.containsKey("OutputPath")) {
            return out;
        }
        Object path = state.get("OutputPath");
        return path == null ? new LinkedHashMap<>() : readOrFail(out, (String) path);
    }

    /** ResultPath: absent or {@code $} replaces, {@code null} discards the result, {@code $.a.b} sets a field. */
    private static Object resultPath(Object path, Map<String, Object> owner, Object raw, Object result) {
        if (!owner.containsKey("ResultPath") || "$".equals(path)) {
            return result;
        }
        if (path == null) {
            return raw;
        }
        String p = (String) path;
        if (!p.startsWith("$.")) {
            throw new AssertionError("unsupported ResultPath " + p);
        }
        Object root = copy(raw);
        if (!(root instanceof Map<?, ?>)) {
            throw new StatesError("States.ResultPathMatchFailure", p);
        }
        Map<String, Object> current = asMap(root);
        String[] parts = p.substring(2).split("\\.");
        for (int i = 0; i < parts.length - 1; i++) {
            Object child = current.get(parts[i]);
            if (!(child instanceof Map<?, ?>)) {
                child = new LinkedHashMap<String, Object>();
                current.put(parts[i], child);
            }
            current = asMap(child);
        }
        current.put(parts[parts.length - 1], result);
        return root;
    }

    private static Object readOrFail(Object root, String path) {
        Object value = read(root, path);
        if (value == MISSING) {
            throw new StatesError("States.Runtime", "path " + path + " not found in " + root);
        }
        return value;
    }

    /** Reads {@code $} and {@code $.a.b}; returns MISSING if a step is absent. */
    private static Object read(Object root, String path) {
        if (!path.startsWith("$")) {
            throw new AssertionError("unsupported path " + path);
        }
        Object current = root;
        int i = 1;
        while (i < path.length()) {
            char c = path.charAt(i);
            if (c == '.') {
                int end = i + 1;
                while (end < path.length() && path.charAt(end) != '.') {
                    end++;
                }
                current = field(current, path.substring(i + 1, end));
                i = end;
            } else {
                throw new AssertionError("unsupported JSONPath " + path);
            }
            if (current == MISSING) {
                return MISSING;
            }
        }
        return current;
    }

    private static Object field(Object current, String name) {
        if (current instanceof Map<?, ?> m && m.containsKey(name)) {
            return m.get(name);
        }
        return MISSING;
    }

    // ---------------------------------------------------------------- payload templates and intrinsics

    @SuppressWarnings("unchecked")
    private static Object template(Object tmpl, Object input, Map<String, Object> context) {
        if (tmpl instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            ((Map<String, Object>) m).forEach((key, value) -> {
                if (key.endsWith(".$")) {
                    out.put(key.substring(0, key.length() - 2), expression(String.valueOf(value), input, context));
                } else {
                    out.put(key, template(value, input, context));
                }
            });
            return out;
        }
        if (tmpl instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            for (Object v : l) {
                out.add(template(v, input, context));
            }
            return out;
        }
        return tmpl;
    }

    private static Object expression(String expr, Object input, Map<String, Object> context) {
        String e = expr.trim();
        if (e.startsWith("$$")) {
            return copy(readOrFail(context, "$" + e.substring(2)));
        }
        if (e.startsWith("$")) {
            return copy(readOrFail(input, e));
        }
        if (e.startsWith("States.")) {
            return intrinsic(e, input, context);
        }
        if (e.startsWith("'") && e.endsWith("'")) {
            return e.substring(1, e.length() - 1).replace("\\'", "'");
        }
        if (e.equals("true") || e.equals("false")) {
            return Boolean.parseBoolean(e);
        }
        throw new AssertionError("unsupported expression " + expr);
    }

    @SuppressWarnings("unchecked")
    private static Object intrinsic(String call, Object input, Map<String, Object> context) {
        int open = call.indexOf('(');
        if (open < 0 || !call.endsWith(")")) {
            throw new AssertionError("malformed intrinsic " + call);
        }
        String fn = call.substring(0, open).trim();
        List<Object> args = new ArrayList<>();
        for (String raw : splitArgs(call.substring(open + 1, call.length() - 1))) {
            args.add(expression(raw, input, context));
        }
        switch (fn) {
            case "States.JsonMerge": {
                if (!(args.get(0) instanceof Map<?, ?> a) || !(args.get(1) instanceof Map<?, ?> b)) {
                    throw new StatesError("States.Runtime", "States.JsonMerge needs two objects: " + args);
                }
                if (Boolean.TRUE.equals(args.get(2))) {
                    throw new AssertionError("deep States.JsonMerge is not supported");
                }
                Map<String, Object> merged = new LinkedHashMap<>((Map<String, Object>) a);
                merged.putAll((Map<String, Object>) b);
                return merged;
            }
            case "States.ArrayLength":
                if (!(args.get(0) instanceof List<?> list)) {
                    throw new StatesError("States.Runtime", "States.ArrayLength needs an array, got " + args.get(0));
                }
                return list.size();
            case "States.Array":
                return args;
            case "States.Format": {
                String format = String.valueOf(args.get(0));
                StringBuilder out = new StringBuilder();
                int next = 1;
                for (int i = 0; i < format.length(); i++) {
                    if (format.startsWith("{}", i)) {
                        if (next >= args.size()) {
                            throw new StatesError("States.Runtime", "States.Format has too few arguments: " + call);
                        }
                        out.append(args.get(next++));
                        i++;
                    } else {
                        out.append(format.charAt(i));
                    }
                }
                if (next != args.size()) {
                    throw new StatesError("States.Runtime", "States.Format has too many arguments: " + call);
                }
                return out.toString();
            }
            case "States.StringToJson":
                try {
                    return new com.fasterxml.jackson.databind.ObjectMapper()
                            .readValue((String) args.get(0), Object.class);
                } catch (java.io.IOException ex) {
                    throw new StatesError("States.Runtime", ex.getMessage());
                }
            default:
                throw new AssertionError("unsupported intrinsic " + fn);
        }
    }

    private static List<String> splitArgs(String s) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        boolean quoted = false;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'' && (i == 0 || s.charAt(i - 1) != '\\')) {
                quoted = !quoted;
            } else if (!quoted && c == '(') {
                depth++;
            } else if (!quoted && c == ')') {
                depth--;
            } else if (!quoted && depth == 0 && c == ',') {
                parts.add(s.substring(start, i));
                start = i + 1;
            }
        }
        if (!s.isBlank()) {
            parts.add(s.substring(start));
        }
        return parts;
    }

    // ---------------------------------------------------------------- Choice rules

    private static boolean evaluate(Map<String, Object> rule, Object input, Map<String, Object> context) {
        if (rule.containsKey("Not")) {
            return !evaluate(asMap(rule.get("Not")), input, context);
        }
        String variable = (String) rule.get("Variable");
        Object value = read(input, variable);
        for (Map.Entry<String, Object> op : rule.entrySet()) {
            String key = op.getKey();
            Object expected = op.getValue();
            if (key.equals("Variable") || key.equals("Next")) {
                continue;
            }
            if (value == MISSING) {
                throw new StatesError("States.Runtime", "Choice variable " + variable + " not found in " + input);
            }
            switch (key) {
                case "IsBoolean":
                    return (value instanceof Boolean) == Boolean.TRUE.equals(expected);
                case "BooleanEquals":
                    return value instanceof Boolean && value.equals(expected);
                case "NumericEquals":
                    return value instanceof Number n && n.doubleValue() == ((Number) expected).doubleValue();
                default:
                    throw new AssertionError("unsupported Choice operator " + key);
            }
        }
        throw new AssertionError("Choice rule without operator: " + rule);
    }

    // ---------------------------------------------------------------- JSON values

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (!(value instanceof Map<?, ?>)) {
            throw new StatesError("States.Runtime", "expected a JSON object but got " + value);
        }
        return (Map<String, Object>) value;
    }

    private static Number number(Object value, Number fallback) {
        return value instanceof Number n ? n : fallback;
    }

    /** Deep copy of a JSON tree (maps, lists, scalars), so states never share mutable values. */
    @SuppressWarnings("unchecked")
    static Object copy(Object value) {
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            ((Map<String, Object>) m).forEach((k, v) -> out.put(k, copy(v)));
            return out;
        }
        if (value instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            l.forEach(v -> out.add(copy(v)));
            return out;
        }
        return value;
    }

    /** Builds a JSON object from alternating key/value pairs; values may be null (unlike {@code Map.of}). */
    static Map<String, Object> json(Object... keyValues) {
        Map<String, Object> out = new HashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }
}
