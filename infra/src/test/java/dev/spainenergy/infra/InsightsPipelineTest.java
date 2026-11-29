package dev.spainenergy.infra;

import static dev.spainenergy.infra.AslSimulator.json;
import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.insightsFunctionId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.StateMachineFixtures.allStates;
import static dev.spainenergy.infra.StateMachineFixtures.invokesFunction;
import static dev.spainenergy.infra.StateMachineFixtures.onlyIngestionTask;
import static dev.spainenergy.infra.StateMachineFixtures.statesOfType;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.infra.AslSimulator.FakeEmrServerless;
import dev.spainenergy.infra.AslSimulator.FakeLambda;
import dev.spainenergy.infra.AslSimulator.JobRunCall;
import dev.spainenergy.infra.AslSimulator.JobRunFailure;
import dev.spainenergy.infra.AslSimulator.LambdaCall;
import dev.spainenergy.infra.AslSimulator.LambdaFailure;
import dev.spainenergy.infra.AslSimulator.Outcome;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #26, criteria 3, 4 and 5: with {@code transform: true} each day runs {@code BronzeToSilver} ->
 * {@code SilverToGold} -> {@code Insights}, and {@code Insights} gets {@code {"date": <the local date the ingestion
 * resolved>}}; without {@code transform} it never runs; a handler exception fails the execution with no retry,
 * only Lambda service errors and throttling are retried (as in {@code Ingest}).
 *
 * <p>Checked on the parsed ASL and by running it through {@link AslSimulator} with fake ingestion and insights
 * Lambdas (the handlers' contracts) and a fake EMR Serverless.
 */
class InsightsPipelineTest {

    private static final String BRONZE_TO_SILVER = "dev.spainenergy.sparkjobs.BronzeToSilverJob";
    private static final String SILVER_TO_GOLD = "dev.spainenergy.sparkjobs.SilverToGoldJob";

    private static final String YESTERDAY_IN_SPAIN = "2026-11-27";
    private static final String FALL_BACK = "2026-10-25"; // 25-hour day in Spain (the spark-jobs fixtures)
    private static final String SPRING_FORWARD = "2026-03-29"; // 23-hour day in Spain

    /** Handler exceptions of the insights Lambda: incomplete day, bad date, Bedrock or Athena errors. */
    private static final String INCOMPLETE_DAY = "java.lang.IllegalStateException";

    private static final String ILLEGAL_ARGUMENT = "java.lang.IllegalArgumentException";
    private static final String BEDROCK_ERROR =
            "software.amazon.awssdk.services.bedrockruntime.model.ThrottlingException";
    private static final String ATHENA_ERROR = "software.amazon.awssdk.services.athena.model.InvalidRequestException";
    private static final String REE_OUTAGE = "dev.spainenergy.ingestion.ports.SourceUnavailableException";

    private static final List<String> SERVICE_ERRORS = List.of(
            "Lambda.ClientExecutionTimeoutException",
            "Lambda.ServiceException",
            "Lambda.AWSLambdaException",
            "Lambda.SdkClientException");
    private static final String THROTTLING = "Lambda.TooManyRequestsException";

    private static final String JOB_RUN_FAILED = "States.TaskFailed";

    @TempDir
    static Path tempDir;

    private static Template template;
    private static String ingestionArn;
    private static String insightsArn;
    private static Map<String, Object> asl;
    private static Map<String, Object> ingestionTask;
    private static Map<String, Object> insightsTask;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
        ingestionArn = "${" + ingestionFunctionId(template) + ".Arn}";
        insightsArn = "${" + insightsFunctionId(template) + ".Arn}";
        asl = StateMachineFixtures.definition(template);
        ingestionTask = onlyIngestionTask(asl, ingestionArn);
        insightsTask = onlyInsightsTask();
    }

    // ---------------------------------------------------------------- fakes

    /**
     * Behaves like the insights handler contract (insights/CLAUDE.md): event {@code {"date": "YYYY-MM-DD"}}, a local
     * Spanish date; writes {@code insights/daily_summary/local_date=<date>/summary.json}. Shared with the other
     * pipeline tests that run {@code transform: true}.
     */
    static Object fakeInsights(Object payload) {
        assertTrue(payload instanceof Map<?, ?>, "the insights payload must be a JSON object, was " + payload);
        Object date = ((Map<?, ?>) payload).get("date");
        assertTrue(date instanceof String, "the insights payload needs a string date: " + payload);
        LocalDate.parse((String) date); // a timestamp or a UTC instant would fail here
        return json("key", "insights/daily_summary/local_date=" + date + "/summary.json");
    }

    private static Object fakeIngestion(Object payload) {
        Object date = ((Map<?, ?>) payload).get("date");
        String resolved = date == null ? YESTERDAY_IN_SPAIN : String.valueOf(date);
        LocalDate.parse(resolved);
        return json(
                "date",
                resolved,
                "keys",
                List.of("bronze/ree/demand-real-time/date=" + resolved + "/demand-real-time.json"));
    }

    private static Outcome run(Object input) {
        return run(input, InsightsPipelineTest::fakeInsights, FakeEmrServerless.ALWAYS_SUCCEEDS);
    }

    private static Outcome run(Object input, FakeLambda insights, FakeEmrServerless emr) {
        return new AslSimulator(asl, ingestionArn, InsightsPipelineTest::fakeIngestion, emr)
                .withLambda(insightsArn, insights)
                .run(input);
    }

    /** Insights fails with {@code errorType} on the first {@code failures} attempts, then behaves normally. */
    private static Outcome runInsightsFailing(Object input, String errorType, int failures) {
        AtomicInteger attempts = new AtomicInteger();
        return run(
                input,
                payload -> {
                    if (attempts.incrementAndGet() <= failures) {
                        throw new LambdaFailure(errorType);
                    }
                    return fakeInsights(payload);
                },
                FakeEmrServerless.ALWAYS_SUCCEEDS);
    }

    private static FakeEmrServerless failing(String jobClass) {
        return parameters -> {
            if (jobClass.equals(jobClass(parameters))) {
                throw new JobRunFailure(JOB_RUN_FAILED);
            }
            return FakeEmrServerless.ALWAYS_SUCCEEDS.startJobRunSync(parameters);
        };
    }

    private static String jobClass(Map<String, Object> parameters) {
        Map<?, ?> submit = (Map<?, ?>) ((Map<?, ?>) parameters.get("JobDriver")).get("SparkSubmit");
        Matcher m = Pattern.compile("--class\\s+(\\S+)").matcher(String.valueOf(submit.get("SparkSubmitParameters")));
        assertTrue(m.find(), "SparkSubmitParameters must name the job with --class: " + parameters);
        return m.group(1);
    }

    private static Map<String, Object> onlyInsightsTask() {
        List<Map<String, Object>> tasks = statesOfType(asl, "Task").stream()
                .filter(t -> invokesFunction(t, insightsArn))
                .toList();
        assertEquals(1, tasks.size(), "expected exactly one Task invoking the insights Lambda: " + tasks);
        return tasks.get(0);
    }

    private static List<Object> insightsPayloads(Outcome outcome) {
        return outcome.callsTo(insightsArn).stream().map(LambdaCall::payload).toList();
    }

    /** The day's steps in execution order: job class (or "Insights") and the date it was given. */
    private static List<String> steps(Outcome outcome) {
        List<Object[]> events = new ArrayList<>();
        for (JobRunCall job : outcome.jobRuns()) {
            events.add(new Object[] {job.seq(), jobClass(job.parameters())});
        }
        for (LambdaCall call : outcome.callsTo(insightsArn)) {
            events.add(new Object[] {call.seq(), "Insights " + ((Map<?, ?>) call.payload()).get("date")});
        }
        events.sort((a, b) -> Integer.compare((Integer) a[0], (Integer) b[0]));
        return events.stream().map(e -> (String) e[1]).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstRetrierFor(Map<String, Object> task, String error) {
        List<?> retriers = InfraFixtures.asList(task.get("Retry"));
        int i = AslSimulator.firstMatching(retriers, error);
        return i < 0 ? null : (Map<String, Object>) retriers.get(i);
    }

    // ================================================================ criterion 3

    @Test
    void transformDayRunsBronzeToSilverThenSilverToGoldThenInsights() {
        Outcome outcome = run(json("dates", List.of(FALL_BACK), "transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(List.of(BRONZE_TO_SILVER, SILVER_TO_GOLD, "Insights " + FALL_BACK), steps(outcome));
    }

    @Test
    void insightsStateIsNamedInsightsAndInvokesTheInsightsLambda() {
        assertTrue(
                allStates(asl).containsKey("Insights"),
                "a state named Insights: " + allStates(asl).keySet());
        assertTrue(invokesFunction(allStates(asl).get("Insights"), insightsArn), "Insights must invoke the Lambda");
    }

    @Test
    void insightsGetsExactlyTheLocalDateOfTheFallBackDay() {
        Outcome outcome = run(json("dates", List.of(FALL_BACK), "transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        // Exactly {"date": "2026-10-25"}: the 25-hour local day, no time, no offset, nothing run-specific.
        assertEquals(List.of(Map.of("date", FALL_BACK)), insightsPayloads(outcome));
    }

    @Test
    void insightsGetsTheDateTheIngestionResolvedWhenTheInputHasNoDates() {
        // With {"transform": true} only the ingestion Lambda knows the day (yesterday in Spain, never a UTC date).
        Outcome outcome = run(json("transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(List.of(Map.of("date", YESTERDAY_IN_SPAIN)), insightsPayloads(outcome));
    }

    @Test
    void insightsGetsTheDateOfTheIngestionResultNotOfTheInput() {
        // A fake ingestion that resolves another day than the input asks for: Insights must take the date from the
        // ingestion result (the local day it wrote), never from the input or the execution's UTC clock.
        Outcome outcome = new AslSimulator(
                        asl,
                        ingestionArn,
                        payload -> json("date", FALL_BACK, "keys", List.of()),
                        FakeEmrServerless.ALWAYS_SUCCEEDS)
                .withLambda(insightsArn, InsightsPipelineTest::fakeInsights)
                .run(json("dates", List.of(SPRING_FORWARD), "transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(List.of(Map.of("date", FALL_BACK)), insightsPayloads(outcome));
    }

    @Test
    void dstDaysEachRunInsightsForTheirOwnDateAfterTheirOwnGold() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD, FALL_BACK), "transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(
                List.of(
                        BRONZE_TO_SILVER,
                        SILVER_TO_GOLD,
                        "Insights " + SPRING_FORWARD,
                        BRONZE_TO_SILVER,
                        SILVER_TO_GOLD,
                        "Insights " + FALL_BACK),
                steps(outcome));
    }

    @Test
    void insightsRunsBeforeTheNextDayIsIngested() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD, FALL_BACK), "transform", true));
        List<LambdaCall> ingestions = outcome.lambdaCalls();
        List<LambdaCall> insights = outcome.callsTo(insightsArn);

        assertEquals(2, ingestions.size());
        assertEquals(2, insights.size());
        for (LambdaCall call : insights) {
            int day = call.mapIndex();
            assertTrue(call.seq() > ingestions.get(day).seq(), "day " + day + " insights after its ingestion");
            if (day + 1 < ingestions.size()) {
                assertTrue(call.seq() < ingestions.get(day + 1).seq(), "day " + day + " insights before the next day");
            }
        }
    }

    @Test
    void reRunningTheSameInputInvokesInsightsWithTheSameDateAgain() {
        // Same date -> same key insights/daily_summary/local_date=2026-10-25/summary.json, overwritten
        // (S3SummaryStore in insights). The pipeline adds nothing run-specific to the payload.
        Map<String, Object> input = json("dates", List.of(FALL_BACK), "transform", true);

        Outcome first = run(input);
        Outcome second = run(input);

        assertTrue(first.succeeded() && second.succeeded());
        assertEquals(1, second.callsTo(insightsArn).size(), "a re-run must summarize the day once");
        assertEquals(insightsPayloads(first), insightsPayloads(second));
    }

    @Test
    void sameDayTwiceInOneExecutionSummarizesItTwiceWithTheSameDate() {
        Outcome outcome = run(json("dates", List.of(FALL_BACK, FALL_BACK), "transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(List.of(Map.of("date", FALL_BACK), Map.of("date", FALL_BACK)), insightsPayloads(outcome));
    }

    @Test
    void insightsIsInvokedSynchronously() {
        Object parameters = insightsTask.get("Parameters");
        if (parameters instanceof Map<?, ?> p) {
            Object type = p.get("InvocationType");
            assertTrue(type == null || "RequestResponse".equals(type), "InvocationType must be RequestResponse");
        }
        assertFalse(String.valueOf(insightsTask.get("Resource")).contains(".waitForTaskToken"));
    }

    @Test
    void failedBronzeToSilverNeverRunsInsights() {
        Outcome outcome = run(
                json("dates", List.of(FALL_BACK), "transform", true),
                InsightsPipelineTest::fakeInsights,
                failing(BRONZE_TO_SILVER));

        assertEquals("FAILED", outcome.status());
        assertEquals(List.of(), outcome.callsTo(insightsArn), "no summary without a fresh gold");
    }

    @Test
    void failedSilverToGoldNeverRunsInsights() {
        Outcome outcome = run(
                json("dates", List.of(FALL_BACK), "transform", true),
                InsightsPipelineTest::fakeInsights,
                failing(SILVER_TO_GOLD));

        assertEquals("FAILED", outcome.status());
        assertEquals(List.of(), outcome.callsTo(insightsArn), "no summary of a gold that failed to refresh");
    }

    // ================================================================ criterion 4

    @Test
    void dailyScheduleInputNeverInvokesInsights() {
        Outcome outcome = run(json());

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(List.of(), outcome.callsTo(insightsArn), "the daily {} run does not refresh gold");
    }

    @Test
    void datesWithoutTransformNeverInvokeInsights() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD, FALL_BACK)));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(2, outcome.lambdaCalls().size(), "both days are still ingested");
        assertEquals(List.of(), outcome.callsTo(insightsArn), "transform defaults to false");
    }

    @Test
    void transformFalseNeverInvokesInsights() {
        Outcome outcome = run(json("dates", List.of(FALL_BACK), "transform", false));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(List.of(), outcome.callsTo(insightsArn));
        assertEquals(List.of(), outcome.jobRuns());
    }

    // ================================================================ criterion 5

    @ParameterizedTest
    @ValueSource(strings = {INCOMPLETE_DAY, ILLEGAL_ARGUMENT, BEDROCK_ERROR, ATHENA_ERROR})
    void handlerExceptionInInsightsFailsTheExecutionWithoutRetry(String errorType) {
        Outcome outcome = runInsightsFailing(json("dates", List.of(FALL_BACK), "transform", true), errorType, 1);

        assertEquals("FAILED", outcome.status(), errorType + " must fail the execution, not be swallowed");
        assertEquals(errorType, outcome.error());
        assertEquals(1, outcome.callsTo(insightsArn).size(), errorType + " must not be retried");
    }

    @ParameterizedTest
    @ValueSource(strings = {INCOMPLETE_DAY, ILLEGAL_ARGUMENT, BEDROCK_ERROR, ATHENA_ERROR, REE_OUTAGE})
    void noRetrierOnInsightsMatchesAHandlerException(String errorType) {
        Map<String, Object> retrier = firstRetrierFor(insightsTask, errorType);

        assertTrue(
                retrier == null || ((Number) retrier.get("MaxAttempts")).intValue() == 0,
                errorType + " must not be retried by Insights: " + retrier);
    }

    @Test
    void insightsRetriersCoverOnlyLambdaServiceErrorsAndThrottling() {
        Set<String> allowed = new java.util.HashSet<>(SERVICE_ERRORS);
        allowed.add(THROTTLING);
        List<?> retriers = InfraFixtures.asList(insightsTask.get("Retry"));

        assertFalse(retriers.isEmpty(), "Insights needs the service-error and throttling retriers");
        for (Object r : retriers) {
            for (Object error : InfraFixtures.asList(((Map<?, ?>) r).get("ErrorEquals"))) {
                assertTrue(allowed.contains(String.valueOf(error)), "Insights must not retry " + error);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Lambda.ClientExecutionTimeoutException",
                "Lambda.ServiceException",
                "Lambda.AWSLambdaException",
                "Lambda.SdkClientException",
                THROTTLING
            })
    void insightsRetriesServiceErrorsAndThrottlingLikeIngest(String error) {
        Map<String, Object> ours = firstRetrierFor(insightsTask, error);
        Map<String, Object> ingest = firstRetrierFor(ingestionTask, error);

        assertNotNull(ours, error + " must be retried by Insights");
        assertNotNull(ingest, error + " is retried by Ingest");
        for (String field : List.of("MaxAttempts", "IntervalSeconds", "BackoffRate")) {
            assertEquals(
                    ((Number) ingest.get(field)).doubleValue(),
                    ((Number) ours.get(field)).doubleValue(),
                    error + ": " + field + " must match Ingest");
        }
    }

    @ParameterizedTest
    @CsvSource({"Lambda.ServiceException, 7", "Lambda.SdkClientException, 7", THROTTLING + ", 4"})
    void persistentTransientErrorInInsightsFailsTheExecutionAfterItsRetries(String error, int expectedCalls) {
        Outcome outcome =
                runInsightsFailing(json("dates", List.of(FALL_BACK), "transform", true), error, Integer.MAX_VALUE);

        assertEquals("FAILED", outcome.status());
        assertEquals(error, outcome.error());
        assertEquals(expectedCalls, outcome.callsTo(insightsArn).size(), "1 attempt + retries for " + error);
    }

    @Test
    void transientErrorThenSuccessSummarizesTheDayWithTheSameDate() {
        Outcome outcome = runInsightsFailing(json("dates", List.of(FALL_BACK), "transform", true), THROTTLING, 1);

        assertTrue(outcome.succeeded(), "a throttled attempt then success must succeed: " + outcome.error());
        assertEquals(List.of(Map.of("date", FALL_BACK), Map.of("date", FALL_BACK)), insightsPayloads(outcome));
        assertEquals(
                1,
                outcome.jobRuns().stream()
                        .filter(j -> SILVER_TO_GOLD.equals(jobClass(j.parameters())))
                        .count(),
                "a retried Insights must not re-run gold");
    }

    @Test
    void failedInsightsStopsTheRunBeforeLaterDays() {
        Outcome outcome = runInsightsFailing(
                json("dates", List.of(SPRING_FORWARD, FALL_BACK), "transform", true), INCOMPLETE_DAY, 1);

        assertEquals("FAILED", outcome.status());
        assertEquals(1, outcome.lambdaCalls().size(), "the next day must not be ingested after a failed summary");
    }

    @Test
    void insightsHasNoCatch() {
        // A Catch would turn a failed summary into a SUCCEEDED execution and the alert would not fire.
        assertFalse(insightsTask.containsKey("Catch"), "Insights must not Catch: " + insightsTask);
    }

    @Test
    void failedInsightsEndsInAStatusTheExistingAlertRuleMatches() {
        Outcome outcome = runInsightsFailing(json("dates", List.of(FALL_BACK), "transform", true), BEDROCK_ERROR, 1);
        List<Object> statuses = new ArrayList<>();
        template.findResources("AWS::Events::Rule").forEach((id, res) -> {
            Object pattern = props(res).get("EventPattern");
            if (pattern instanceof Map<?, ?> p
                    && InfraFixtures.asList(p.get("source")).contains("aws.states")) {
                statuses.addAll(InfraFixtures.asList(((Map<?, ?>) p.get("detail")).get("status")));
            }
        });

        assertEquals(
                1,
                template.findResources("AWS::Events::Rule").values().stream()
                        .filter(r ->
                                String.valueOf(props(r).get("EventPattern")).contains("aws.states"))
                        .count(),
                "the existing pipeline alert rule, no new one for insights");
        assertTrue(
                statuses.contains(outcome.status()), "the alert rule must match " + outcome.status() + ": " + statuses);
    }
}
