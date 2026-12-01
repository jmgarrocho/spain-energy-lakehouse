package dev.spainenergy.infra;

import static dev.spainenergy.infra.AslSimulator.json;
import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.insightsFunctionId;
import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.render;
import static dev.spainenergy.infra.StateMachineFixtures.allStates;
import static dev.spainenergy.infra.StateMachineFixtures.deepContains;
import static dev.spainenergy.infra.StateMachineFixtures.invokesFunction;
import static dev.spainenergy.infra.StateMachineFixtures.onlyIngestionTask;
import static dev.spainenergy.infra.StateMachineFixtures.stateMachineId;
import static dev.spainenergy.infra.StateMachineFixtures.stateMachineProps;
import static dev.spainenergy.infra.StateMachineFixtures.statesOfType;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.spainenergy.infra.AslSimulator.LambdaCall;
import dev.spainenergy.infra.AslSimulator.LambdaFailure;
import dev.spainenergy.infra.AslSimulator.Outcome;
import dev.spainenergy.infra.AslSimulator.Visit;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #9, criteria 1 to 4 and the re-run part of 6: the {@code DailyPipeline} state machine.
 *
 * <p>The template cannot execute, so each behaviour is checked twice: structurally on the parsed ASL (Map,
 * MaxConcurrency, Choice, Retry) and by running the parsed ASL through {@link AslSimulator} with a fake ingestion
 * Lambda that behaves like the real handler's contract ({@code {"date": "YYYY-MM-DD"}} or no date -> yesterday in
 * Spain; returns {@code {"date", "keys"}}; an invalid date throws {@code IllegalArgumentException}).
 */
class DailyPipelineTest {

    /** What the fake Lambda resolves an absent date to: "yesterday in Spain" for the test. */
    private static final String YESTERDAY_IN_SPAIN = "2026-11-27";

    private static final String SPRING_FORWARD = "2025-03-30"; // 23-hour day in Spain
    private static final String FALL_BACK = "2025-10-26"; // 25-hour day in Spain

    private static final String SOURCE_UNAVAILABLE = "dev.spainenergy.ingestion.ports.SourceUnavailableException";
    private static final String ILLEGAL_ARGUMENT = "java.lang.IllegalArgumentException";

    @TempDir
    static Path tempDir;

    private static Template template;
    private static String functionArn;
    private static String insightsArn;
    private static Map<String, Object> asl;
    private static Map<String, Object> ingestionTask;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
        functionArn = "${" + ingestionFunctionId(template) + ".Arn}";
        insightsArn = "${" + insightsFunctionId(template) + ".Arn}";
        asl = StateMachineFixtures.definition(template);
        ingestionTask = onlyIngestionTask(asl, functionArn);
    }

    // ---------------------------------------------------------------- fakes

    /** Behaves like the ingestion handler contract (see ingestion IngestionHandlerTest). */
    private static Object fakeIngestion(Object payload) {
        assertTrue(payload instanceof Map<?, ?>, "the Lambda payload must be a JSON object, was " + payload);
        Object date = ((Map<?, ?>) payload).get("date");
        String resolved = date == null ? YESTERDAY_IN_SPAIN : String.valueOf(date);
        try {
            LocalDate.parse(resolved);
        } catch (DateTimeParseException e) {
            throw new LambdaFailure(ILLEGAL_ARGUMENT);
        }
        return json(
                "date",
                resolved,
                "keys",
                List.of("bronze/ree/demand-real-time/date=" + resolved + "/demand-real-time.json"));
    }

    private static Outcome run(Object input) {
        return new AslSimulator(asl, functionArn, DailyPipelineTest::fakeIngestion)
                .withLambda(insightsArn, InsightsPipelineTest::fakeInsights)
                .run(input);
    }

    private static Outcome runFailingWith(Object input, String errorType, int failures) {
        AtomicInteger calls = new AtomicInteger();
        return new AslSimulator(asl, functionArn, payload -> {
                    if (calls.incrementAndGet() <= failures) {
                        throw new LambdaFailure(errorType);
                    }
                    return fakeIngestion(payload);
                })
                .withLambda(insightsArn, InsightsPipelineTest::fakeInsights)
                .run(input);
    }

    private static List<Object> payloadDates(Outcome outcome) {
        List<Object> dates = new ArrayList<>();
        for (Object payload : outcome.payloads()) {
            dates.add(((Map<?, ?>) payload).get("date"));
        }
        return dates;
    }

    private static Map<String, Object> parseJson(String s) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> m = new ObjectMapper().readValue(s, Map.class);
        return m;
    }

    private static Map<?, ?> scheduleTarget() {
        return (Map<?, ?>) props(template.findResources("AWS::Scheduler::Schedule")
                        .get(onlyLogicalId(template, "AWS::Scheduler::Schedule")))
                .get("Target");
    }

    // ================================================================ criterion 1

    @Test
    void stackHasOneStandardStateMachineNamedDailyPipeline() {
        template.resourceCountIs("AWS::StepFunctions::StateMachine", 1);
        String id = stateMachineId(template);
        Map<String, Object> p = stateMachineProps(template);

        Object type = p.get("StateMachineType");
        assertTrue(type == null || "STANDARD".equals(type), "must be a Standard state machine, was " + type);
        assertTrue(
                id.startsWith("DailyPipeline")
                        || String.valueOf(p.get("StateMachineName")).contains("DailyPipeline"),
                "the state machine must be the DailyPipeline construct, logical id " + id);
    }

    @Test
    void dailyScheduleStartsTheDailyPipeline() {
        String smId = stateMachineId(template);
        String arn = render(scheduleTarget().get("Arn"));

        assertTrue(
                arn.equals("${" + smId + "}") || arn.equals("${" + smId + ".Arn}"),
                "the schedule must start " + smId + " but targets " + arn);
    }

    @Test
    void dailyScheduleNoLongerInvokesTheIngestionLambda() {
        String fnId = ingestionFunctionId(template);
        template.findResources("AWS::Scheduler::Schedule")
                .forEach((id, schedule) -> assertFalse(
                        render(((Map<?, ?>) props(schedule).get("Target")).get("Arn"))
                                .contains(fnId),
                        id + " must not target the ingestion Lambda directly"));
    }

    @Test
    void dailyScheduleStartsTheExecutionWithEmptyInput() throws IOException {
        Object input = scheduleTarget().get("Input");

        assertNotNull(input, "the schedule must pass {} as the execution input");
        assertEquals(Map.of(), parseJson(String.valueOf(input)));
    }

    @Test
    void dailyScheduleKeepsMadridTimeZoneBoundedRetriesAndTheFailureQueueAsDlq() {
        Map<String, Object> schedule = props(template.findResources("AWS::Scheduler::Schedule")
                .get(onlyLogicalId(template, "AWS::Scheduler::Schedule")));
        Map<?, ?> target = scheduleTarget();
        String queueArn = "${" + onlyLogicalId(template, "AWS::SQS::Queue") + ".Arn}";

        assertEquals("Europe/Madrid", schedule.get("ScheduleExpressionTimezone"));
        Map<?, ?> retry = (Map<?, ?>) target.get("RetryPolicy");
        assertNotNull(retry, "RetryPolicy must be explicit (the default retries 185 times over 24 h)");
        int attempts = ((Number) retry.get("MaximumRetryAttempts")).intValue();
        assertTrue(attempts > 0 && attempts < 185, "schedule retries must exist and be bounded, was " + attempts);
        Map<?, ?> dlq = (Map<?, ?>) target.get("DeadLetterConfig");
        assertNotNull(dlq, "the schedule target must keep the failure queue as its DLQ");
        assertEquals(queueArn, render(dlq.get("Arn")));
    }

    @Test
    void ingestionLambdaHasNoAsyncRetriesNorDeadLetterQueueOfItsOwn() {
        String fnId = ingestionFunctionId(template);
        Map<String, Object> fn =
                props(template.findResources("AWS::Lambda::Function").get(fnId));

        assertFalse(fn.containsKey("DeadLetterConfig"), "retries and failures now live in the state machine");
        // Explicit 0, not absent: without an EventInvokeConfig Lambda's default of 2 async retries applies.
        Map<String, Map<String, Object>> configs = new HashMap<>();
        template.findResources("AWS::Lambda::EventInvokeConfig").forEach((id, res) -> {
            if (render(props(res).get("FunctionName")).contains(fnId)) {
                configs.put(id, props(res));
            }
        });
        assertEquals(1, configs.size(), "the ingestion Lambda needs exactly one EventInvokeConfig, was " + configs);
        Map<String, Object> config = configs.values().iterator().next();
        assertEquals(0, ((Number) config.get("MaximumRetryAttempts")).intValue(), "no async retries");
        assertNull(config.get("DestinationConfig"), "the ingestion Lambda must have no async destination");
    }

    @Test
    void ingestionIsInvokedSynchronouslySoErrorsReachTheStateMachine() {
        Object parameters = ingestionTask.get("Parameters");
        if (parameters instanceof Map<?, ?> p) {
            Object type = p.get("InvocationType");
            assertTrue(type == null || "RequestResponse".equals(type), "InvocationType must be RequestResponse");
        }
        String resource = String.valueOf(ingestionTask.get("Resource"));
        assertFalse(resource.contains(".waitForTaskToken"), "ingestion must not wait for a task token");
    }

    // ================================================================ criterion 2

    @Test
    void emptyInputIngestsYesterdayInSpainThroughTheLambdaDefault() {
        Outcome outcome = run(json());

        assertTrue(outcome.succeeded(), "execution with {} must succeed, failed with " + outcome.error());
        assertEquals(1, outcome.lambdaCalls().size(), "{} must ingest exactly one day");
        Map<?, ?> payload = (Map<?, ?>) outcome.payloads().get(0);
        assertNull(payload.get("date"), "an absent date must reach the Lambda as null/absent, was " + payload);
    }

    @Test
    void dstDatesAreIngestedOneAtATimeInTheGivenOrder() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD, FALL_BACK)));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(List.of(SPRING_FORWARD, FALL_BACK), payloadDates(outcome));
    }

    @Test
    void datesAreNotReorderedNorSorted() {
        Outcome outcome = run(json("dates", List.of(FALL_BACK, SPRING_FORWARD)));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(List.of(FALL_BACK, SPRING_FORWARD), payloadDates(outcome));
    }

    @Test
    void eachDayPassesOnlyItsOwnDateToTheLambda() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD, FALL_BACK)));

        for (int i = 0; i < outcome.lambdaCalls().size(); i++) {
            LambdaCall call = outcome.lambdaCalls().get(i);
            assertEquals(
                    Integer.valueOf(i), call.mapIndex(), "day " + i + " must be ingested inside Map iteration " + i);
            assertFalse(
                    deepContains(call.payload(), i == 0 ? FALL_BACK : SPRING_FORWARD),
                    "the payload of day " + i + " must not carry the other day: " + call.payload());
        }
    }

    // Decided in #9: input that would succeed without doing anything fails, so it sends the alert.

    @Test
    void emptyDatesListFailsAsInvalidInputWithoutIngesting() {
        Outcome outcome = run(json("dates", List.of()));

        assertEquals("FAILED", outcome.status());
        assertEquals("InvalidInput", outcome.error());
        // Every Lambda, not only the REE days: no IngestWeather call either (#35).
        assertEquals(0, outcome.allLambdaCalls().size());
    }

    @Test
    void nonBooleanTransformFailsAsInvalidInputWithoutIngesting() {
        Map<String, Object> input = new HashMap<>();
        input.put("dates", List.of(SPRING_FORWARD));
        input.put("transform", "true");

        Outcome outcome = run(input);

        assertEquals("FAILED", outcome.status());
        assertEquals("InvalidInput", outcome.error());
        // Every Lambda, not only the REE days: no IngestWeather call either (#35).
        assertEquals(0, outcome.allLambdaCalls().size());
    }

    @Test
    void datesThatAreNotAListFailBeforeIngesting() {
        Outcome outcome = run(json("dates", SPRING_FORWARD));

        assertEquals("FAILED", outcome.status());
        assertEquals("States.Runtime", outcome.error());
        // Every Lambda, not only the REE days: no IngestWeather call either (#35).
        assertEquals(0, outcome.allLambdaCalls().size());
    }

    @Test
    void mapDiscardsItsPerDayResults() {
        // Decided in #9: a long backfill must not grow the payload toward the 256 KiB quota.
        Map<String, Object> map = statesOfType(asl, "Map").get(0);

        assertTrue(map.containsKey("ResultPath"), "the Map must set ResultPath");
        assertNull(map.get("ResultPath"), "the Map must discard its results (ResultPath null)");
    }

    @Test
    void daysRunInAMapWithMaxConcurrencyOne() {
        List<Map<String, Object>> maps = statesOfType(asl, "Map");
        assertEquals(1, maps.size(), "expected exactly one Map over the days: " + maps);
        Map<String, Object> map = maps.get(0);

        assertEquals(1, ((Number) map.get("MaxConcurrency")).intValue(), "days must run one at a time");
        assertTrue(
                String.valueOf(map.get("ItemsPath")).endsWith("dates"),
                "the Map must iterate the dates, ItemsPath was " + map.get("ItemsPath"));
        Object processor = map.containsKey("ItemProcessor") ? map.get("ItemProcessor") : map.get("Iterator");
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> inner = allStates((Map<String, Object>) processor);
        assertTrue(inner.containsValue(ingestionTask), "the ingestion Task must run inside the Map, once per day");
    }

    @Test
    void mapItemSelectorPassesEachDateFromTheMapItem() {
        Map<String, Object> map = statesOfType(asl, "Map").get(0);
        Object selector = map.containsKey("ItemSelector") ? map.get("ItemSelector") : map.get("Parameters");

        assertNotNull(selector, "the Map must build each iteration's input with ItemSelector");
        assertTrue(
                deepContains(selector, "$$.Map.Item.Value"),
                "the ItemSelector must take the date from $$.Map.Item.Value: " + selector);
    }

    // ================================================================ criterion 3

    private static Set<String> visitedStates(Outcome outcome) {
        return outcome.visits().stream().map(Visit::state).collect(Collectors.toSet());
    }

    /** States that run only when transform is on: the transform placeholder (whatever it is called). */
    private static Set<String> transformStates() {
        Set<String> on = visitedStates(run(json("dates", List.of(SPRING_FORWARD), "transform", true)));
        Set<String> off = visitedStates(run(json("dates", List.of(SPRING_FORWARD), "transform", false)));
        Set<String> onlyOn = new java.util.HashSet<>(on);
        onlyOn.removeAll(off);
        return onlyOn;
    }

    @Test
    void transformRunsAfterIngestionWhenInputSetsTransformTrue() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD, FALL_BACK), "transform", true));
        Set<String> transform = transformStates();

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertFalse(transform.isEmpty(), "\"transform\": true must run a transform step");
        for (LambdaCall call : outcome.lambdaCalls()) {
            boolean transformAfterIngestion = outcome.visits().stream()
                    .anyMatch(v -> transform.contains(v.state())
                            && java.util.Objects.equals(call.mapIndex(), v.mapIndex())
                            && v.seq() > call.seq());
            assertTrue(transformAfterIngestion, "day " + call.mapIndex() + " must transform after ingesting");
        }
    }

    @Test
    void transformIsOffByDefault() {
        Set<String> transform = transformStates();

        assertTrue(visitedStates(run(json())).stream().noneMatch(transform::contains), "{} must not transform");
        assertTrue(
                visitedStates(run(json("dates", List.of(SPRING_FORWARD, FALL_BACK)))).stream()
                        .noneMatch(transform::contains),
                "dates without transform must not transform");
    }

    @Test
    void transformReceivesTheDateResolvedByIngestion() {
        // With {} only the Lambda knows the date (yesterday in Spain): the transform must get it from the result.
        Outcome outcome = run(json("transform", true));
        Set<String> transform = transformStates();

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        List<Visit> transformVisits = outcome.visits().stream()
                .filter(v -> transform.contains(v.state()))
                .toList();
        assertFalse(transformVisits.isEmpty(), "{\"transform\": true} must run the transform");
        assertTrue(
                transformVisits.stream().anyMatch(v -> deepContains(v.effectiveInput(), YESTERDAY_IN_SPAIN)),
                "the transform must receive the date resolved by ingestion (" + YESTERDAY_IN_SPAIN + "): "
                        + transformVisits);
    }

    @Test
    void eachDayTransformsItsOwnDate() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD, FALL_BACK), "transform", true));
        Set<String> transform = transformStates();
        List<String> days = List.of(SPRING_FORWARD, FALL_BACK);

        for (int i = 0; i < days.size(); i++) {
            int day = i;
            assertTrue(
                    outcome.visits().stream()
                            .filter(v -> transform.contains(v.state())
                                    && Integer.valueOf(day).equals(v.mapIndex()))
                            .anyMatch(v -> deepContains(v.effectiveInput(), days.get(day))),
                    "day " + day + " must transform " + days.get(day));
        }
    }

    @Test
    void everyTaskIsTheIngestionLambdaAnEmrServerlessJobRunOrTheInsightsLambda() {
        // #10 replaced the transform placeholder with EMR Serverless jobs (see TransformJobsTest); #26 added
        // the insights Lambda after gold (see InsightsPipelineTest).
        for (Map<String, Object> task : statesOfType(asl, "Task")) {
            assertTrue(
                    invokesFunction(task, functionArn)
                            || AslSimulator.isStartJobRunSync(task.get("Resource"))
                            || invokesFunction(task, insightsArn),
                    "unexpected Task: " + task);
        }
    }

    @Test
    void choiceDecidesTransformOnABooleanTrueFlag() {
        boolean found = false;
        for (Map<String, Object> choice : statesOfType(asl, "Choice")) {
            for (Object rule : InfraFixtures.asList(choice.get("Choices"))) {
                found |= String.valueOf(rule).contains("transform") && deepContains(rule, Boolean.TRUE);
            }
        }
        assertTrue(found, "a Choice must test the transform flag against true");
    }

    // ================================================================ criterion 4

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstRetrierFor(String error) {
        List<?> retriers = InfraFixtures.asList(ingestionTask.get("Retry"));
        int i = AslSimulator.firstMatching(retriers, error);
        return i < 0 ? null : (Map<String, Object>) retriers.get(i);
    }

    // Decided in #9: Lambda service errors get the fast CDK default retrier, throttling and REE outages a slow one.
    private static final List<String> SERVICE_ERRORS = List.of(
            "Lambda.ClientExecutionTimeoutException",
            "Lambda.ServiceException",
            "Lambda.AWSLambdaException",
            "Lambda.SdkClientException");

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Lambda.ClientExecutionTimeoutException",
                "Lambda.ServiceException",
                "Lambda.AWSLambdaException",
                "Lambda.SdkClientException"
            })
    void lambdaServiceErrorIsRetriedFastSixTimes(String error) {
        // ASL uses only the first retrier that matches.
        Map<String, Object> retrier = firstRetrierFor(error);

        assertNotNull(retrier, error + " must be retried by the ingestion Task");
        assertEquals(6, ((Number) retrier.get("MaxAttempts")).intValue(), error + ": MaxAttempts");
        assertEquals(2, ((Number) retrier.get("IntervalSeconds")).intValue(), error + ": IntervalSeconds");
        assertEquals(2.0, ((Number) retrier.get("BackoffRate")).doubleValue(), error + ": BackoffRate");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Lambda.TooManyRequestsException", SOURCE_UNAVAILABLE})
    void throttlingAndReeOutageAreRetriedSlowlyThreeTimes(String error) {
        Map<String, Object> retrier = firstRetrierFor(error);

        assertNotNull(retrier, error + " must be retried by the ingestion Task");
        assertEquals(3, ((Number) retrier.get("MaxAttempts")).intValue(), error + ": MaxAttempts");
        assertEquals(30, ((Number) retrier.get("IntervalSeconds")).intValue(), error + ": IntervalSeconds");
        assertEquals(2.0, ((Number) retrier.get("BackoffRate")).doubleValue(), error + ": BackoffRate");
        assertTrue(
                Collections.disjoint(InfraFixtures.asList(retrier.get("ErrorEquals")), SERVICE_ERRORS),
                "the slow retrier must not also catch service errors: " + retrier);
    }

    @ParameterizedTest
    @CsvSource({
        "Lambda.ServiceException, 7",
        "Lambda.SdkClientException, 7",
        "Lambda.TooManyRequestsException, 4",
        SOURCE_UNAVAILABLE + ", 4"
    })
    void persistentTransientErrorFailsTheExecutionAfterItsRetries(String error, int expectedCalls) {
        Outcome outcome = runFailingWith(json("dates", List.of(SPRING_FORWARD)), error, Integer.MAX_VALUE);

        assertEquals("FAILED", outcome.status(), error + " on every attempt must fail the execution");
        assertEquals(expectedCalls, outcome.lambdaCalls().size(), "1 attempt + retries for " + error);
        List<Double> delays =
                outcome.retries().stream().map(r -> r.delaySeconds()).toList();
        for (int i = 1; i < delays.size(); i++) {
            assertTrue(delays.get(i) > delays.get(i - 1), "backoff must grow between retries: " + delays);
        }
    }

    @Test
    void transientErrorThenSuccessIngestsTheDayOnce() {
        Outcome outcome = runFailingWith(json("dates", List.of(SPRING_FORWARD)), SOURCE_UNAVAILABLE, 1);

        assertTrue(outcome.succeeded(), "one REE outage then success must succeed, failed with " + outcome.error());
        assertEquals(List.of(SPRING_FORWARD, SPRING_FORWARD), payloadDates(outcome));
    }

    @Test
    void validationErrorIsNotRetried() {
        Map<String, Object> retrier = firstRetrierFor(ILLEGAL_ARGUMENT);

        assertTrue(
                retrier == null || ((Number) retrier.get("MaxAttempts")).intValue() == 0,
                "IllegalArgumentException must not be retried: " + retrier);
        Outcome outcome = run(json("dates", List.of("2025-02-30")));
        assertEquals(1, outcome.lambdaCalls().size(), "a bad date must be tried once");
    }

    @Test
    void validationErrorFailsTheExecution() {
        Outcome outcome = run(json("dates", List.of("not-a-date")));

        assertEquals("FAILED", outcome.status(), "a bad date must fail the execution, not be swallowed by a Catch");
    }

    @Test
    void validationErrorStopsTheRunBeforeLaterDays() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD, "2025-02-30", FALL_BACK)));

        assertEquals("FAILED", outcome.status());
        assertEquals(List.of(SPRING_FORWARD, "2025-02-30"), payloadDates(outcome), "days run one at a time");
    }

    // ================================================================ criterion 6 (re-runs)

    // The real guarantee (deterministic bronze key, overwrite) is
    // IngestionHandlerTest.reRunForSameDateLeavesOneObjectWithLatestResponse. This test only checks that the
    // pipeline adds nothing run-specific (execution id, timestamp) to the payload (decided in #9).
    @Test
    void reRunningTheSameDayInvokesIngestionWithTheSameDate() {
        Map<String, Object> input = json("dates", List.of(SPRING_FORWARD));

        Outcome first = run(input);
        Outcome second = run(input);

        assertTrue(first.succeeded() && second.succeeded());
        // Same date -> same bronze key in the Lambda (bronze/<source>/<dataset>/date=YYYY-MM-DD/...), overwritten.
        assertEquals(first.payloads(), second.payloads());
        assertEquals(1, second.lambdaCalls().size(), "a re-run must not ingest the day twice");
    }

    @Test
    void ingestionLambdaIsTheOnlyStepThatTouchesBronze() {
        // Nothing else in the pipeline writes S3 (no s3: SDK integrations), so bronze only gets the Lambda's
        // deterministic keys.
        allStates(asl)
                .forEach((name, state) -> assertFalse(
                        String.valueOf(state.get("Resource")).contains(":s3:"), name + " must not write S3 directly"));
    }
}
