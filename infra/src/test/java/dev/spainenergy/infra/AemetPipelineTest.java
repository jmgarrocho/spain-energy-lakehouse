package dev.spainenergy.infra;

import static dev.spainenergy.infra.AslSimulator.json;
import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.insightsFunctionId;
import static dev.spainenergy.infra.StateMachineFixtures.allStates;
import static dev.spainenergy.infra.StateMachineFixtures.invokesFunction;
import static dev.spainenergy.infra.StateMachineFixtures.onlyIngestionTask;
import static dev.spainenergy.infra.StateMachineFixtures.statesInsideMaps;
import static dev.spainenergy.infra.StateMachineFixtures.statesOfType;
import static dev.spainenergy.infra.StateMachineFixtures.topLevelState;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.infra.AslSimulator.FakeEmrServerless;
import dev.spainenergy.infra.AslSimulator.FakeLambda;
import dev.spainenergy.infra.AslSimulator.JobRunCall;
import dev.spainenergy.infra.AslSimulator.LambdaCall;
import dev.spainenergy.infra.AslSimulator.LambdaFailure;
import dev.spainenergy.infra.AslSimulator.Outcome;
import dev.spainenergy.infra.AslSimulator.Visit;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #35, criteria 2 to 6: after {@code EachDay} succeeds, {@code IngestWeather} invokes the ingestion Lambda
 * once with exactly {@code {"source": "aemet"}}, with the same retriers as {@code Ingest}; an AEMET failure fails the
 * execution after REE already ran; re-runs send the same payload; invalid inputs never reach any Lambda.
 *
 * <p>Checked on the parsed ASL and by running it through {@link AslSimulator} with a fake ingestion Lambda that
 * follows the handler contract for both sources (REE: {@code {"date": ...}}; AEMET: {@code {"source": "aemet"}}).
 */
class AemetPipelineTest {

    private static final String YESTERDAY_IN_SPAIN = "2026-11-27";
    private static final String AEMET_NEWEST_DAY = "2026-11-23"; // today in Spain minus 5
    private static final String FALL_BACK = "2026-10-25"; // 25-hour day in Spain
    private static final String SPRING_FORWARD = "2026-03-29"; // 23-hour day in Spain

    private static final Map<String, Object> AEMET_PAYLOAD = Map.of("source", "aemet");

    private static final String SOURCE_UNAVAILABLE = "dev.spainenergy.ingestion.ports.SourceUnavailableException";
    private static final String THROTTLING = "Lambda.TooManyRequestsException";
    private static final String SSM_PARAMETER_NOT_FOUND =
            "software.amazon.awssdk.services.ssm.model.ParameterNotFoundException";
    private static final String SSM_ACCESS_DENIED = "software.amazon.awssdk.services.ssm.model.SsmException";

    @TempDir
    static Path tempDir;

    private static Template template;
    private static String ingestionArn;
    private static String insightsArn;
    private static Map<String, Object> asl;
    private static Map<String, Object> ingestTask;
    private static Map<String, Object> weatherTask;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
        ingestionArn = "${" + ingestionFunctionId(template) + ".Arn}";
        insightsArn = "${" + insightsFunctionId(template) + ".Arn}";
        asl = StateMachineFixtures.definition(template);
        ingestTask = onlyIngestionTask(asl, ingestionArn);
        weatherTask = topLevelState(asl, "IngestWeather");
    }

    // ---------------------------------------------------------------- fakes

    private static boolean isAemet(Object payload) {
        return payload instanceof Map<?, ?> m && m.containsKey("source");
    }

    /**
     * The ingestion handler contract for both sources: REE gets {@code {"date": ...}} (absent date = yesterday in
     * Spain); AEMET gets {@code {"source": "aemet"}} (no date = the newest published day).
     */
    private static Object fakeIngestion(Object payload) {
        assertTrue(payload instanceof Map<?, ?>, "the Lambda payload must be a JSON object, was " + payload);
        Map<?, ?> p = (Map<?, ?>) payload;
        if (isAemet(p)) {
            assertEquals(AEMET_PAYLOAD, p, "the AEMET payload must be exactly {\"source\": \"aemet\"}");
            return json(
                    "source",
                    "aemet",
                    "date",
                    AEMET_NEWEST_DAY,
                    "keys",
                    List.of("bronze/aemet/climatology-daily/date=" + AEMET_NEWEST_DAY + "/climatology.json"));
        }
        Object date = p.get("date");
        String resolved = date == null ? YESTERDAY_IN_SPAIN : String.valueOf(date);
        LocalDate.parse(resolved);
        return json(
                "date",
                resolved,
                "keys",
                List.of("bronze/ree/demand-real-time/date=" + resolved + "/demand-real-time.json"));
    }

    /** AEMET fails with {@code errorType} on every attempt; REE behaves normally. */
    private static FakeLambda aemetFailing(String errorType) {
        return payload -> {
            if (isAemet(payload)) {
                throw new LambdaFailure(errorType);
            }
            return fakeIngestion(payload);
        };
    }

    /** REE fails with {@code errorType} on every attempt; AEMET behaves normally. */
    private static FakeLambda reeFailing(String errorType) {
        return payload -> {
            if (!isAemet(payload)) {
                throw new LambdaFailure(errorType);
            }
            return fakeIngestion(payload);
        };
    }

    private static Outcome run(Object input) {
        return run(input, AemetPipelineTest::fakeIngestion);
    }

    private static Outcome run(Object input, FakeLambda ingestion) {
        return new AslSimulator(asl, ingestionArn, ingestion, FakeEmrServerless.ALWAYS_SUCCEEDS)
                .withLambda(insightsArn, InsightsPipelineTest::fakeInsights)
                .run(input);
    }

    private static List<LambdaCall> weatherCalls(Outcome outcome) {
        return outcome.ingestionCallsOutsideMap(ingestionArn);
    }

    /** Top-level states (outside the Map) in the order they ran. */
    private static List<String> topLevelPath(Outcome outcome) {
        return outcome.visits().stream()
                .filter(v -> v.mapIndex() == null)
                .map(Visit::state)
                .toList();
    }

    private static Map<String, Object> input(Object... keyValues) {
        return json(keyValues);
    }

    // ================================================================ criterion 2: one IngestWeather after EachDay

    @Test
    void ingestWeatherIsATopLevelTaskInvokingTheIngestionLambda() {
        assertNotNull(weatherTask, "the state machine needs a top-level IngestWeather state");
        assertEquals("Task", weatherTask.get("Type"));
        assertTrue(invokesFunction(weatherTask, ingestionArn), "IngestWeather must invoke the ingestion Lambda");
    }

    @Test
    void ingestWeatherIsNotInsideTheMap() {
        assertFalse(statesInsideMaps(asl).contains(weatherTask), "IngestWeather runs once per execution, not per day");
    }

    @Test
    void eachDayIsFollowedByIngestWeather() {
        Map<String, Object> eachDay = topLevelState(asl, "EachDay");
        assertNotNull(eachDay, "the Map over the days must be the top-level state EachDay");
        assertEquals("Map", eachDay.get("Type"));
        assertEquals("IngestWeather", eachDay.get("Next"), "EachDay must go to IngestWeather");
    }

    @Test
    void ingestWeatherIsInvokedSynchronously() {
        Object parameters = weatherTask.get("Parameters");
        if (parameters instanceof Map<?, ?> p) {
            Object type = p.get("InvocationType");
            assertTrue(type == null || "RequestResponse".equals(type), "InvocationType must be RequestResponse");
        }
        assertFalse(String.valueOf(weatherTask.get("Resource")).contains(".waitForTaskToken"));
    }

    @Test
    void scheduledRunInvokesIngestWeatherOnceWithExactlySourceAemet() {
        Outcome outcome = run(input());

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        List<LambdaCall> weather = weatherCalls(outcome);
        assertEquals(1, weather.size(), "one AEMET call per execution: " + weather);
        assertEquals(AEMET_PAYLOAD, weather.get(0).payload());
    }

    @Test
    void backfillRunInvokesIngestWeatherOnceWithoutAnyDate() {
        Outcome outcome = run(input("dates", List.of(SPRING_FORWARD, FALL_BACK)));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        List<LambdaCall> weather = weatherCalls(outcome);
        assertEquals(1, weather.size(), "one AEMET call per execution, not per day: " + weather);
        assertEquals(AEMET_PAYLOAD, weather.get(0).payload(), "the backfill dates must not reach AEMET");
        assertEquals(2, outcome.lambdaCalls().size(), "both REE days are still ingested");
    }

    @Test
    void ingestWeatherRunsAfterEveryDayWasIngested() {
        Outcome outcome = run(input("dates", List.of(SPRING_FORWARD, FALL_BACK)));

        int weatherSeq = weatherCalls(outcome).get(0).seq();
        for (LambdaCall ree : outcome.lambdaCalls()) {
            assertTrue(ree.seq() < weatherSeq, "REE day " + ree.mapIndex() + " must run before IngestWeather");
        }
    }

    @Test
    void reeIngestPayloadStaysDateOnlyWithoutSource() {
        for (Object input : List.of(input(), input("dates", List.of(SPRING_FORWARD, FALL_BACK)))) {
            Outcome outcome = run(input);
            assertFalse(outcome.lambdaCalls().isEmpty());
            for (LambdaCall call : outcome.lambdaCalls()) {
                Map<?, ?> payload = (Map<?, ?>) call.payload();
                assertFalse(payload.containsKey("source"), "the REE payload gets no source: " + payload);
                assertTrue(payload.keySet().stream().allMatch("date"::equals), "REE payload is {date}: " + payload);
            }
        }
    }

    @Test
    void backfillDaysReachReeWithTheirDates() {
        Outcome outcome = run(input("dates", List.of(SPRING_FORWARD, FALL_BACK)));

        assertEquals(
                List.of(SPRING_FORWARD, FALL_BACK),
                outcome.payloads().stream()
                        .map(p -> ((Map<?, ?>) p).get("date"))
                        .toList());
    }

    @Test
    void ingestWeatherHasTheSameRetriersAsIngest() {
        assertEquals(ingestTask.get("Retry"), weatherTask.get("Retry"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Lambda.ClientExecutionTimeoutException",
                "Lambda.ServiceException",
                "Lambda.AWSLambdaException",
                "Lambda.SdkClientException"
            })
    void ingestWeatherRetriesServiceErrorsFastFirst(String error) {
        Map<String, Object> retrier = firstRetrierFor(weatherTask, error);

        assertNotNull(retrier, error + " must be retried by IngestWeather");
        assertEquals(0, firstRetrierIndex(weatherTask, error), "the CDK service-error retrier comes first");
        assertEquals(6, ((Number) retrier.get("MaxAttempts")).intValue());
        assertEquals(2, ((Number) retrier.get("IntervalSeconds")).intValue());
        assertEquals(2.0, ((Number) retrier.get("BackoffRate")).doubleValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {THROTTLING, SOURCE_UNAVAILABLE})
    void ingestWeatherRetriesThrottlingAndAemetOutagesSlowly(String error) {
        Map<String, Object> retrier = firstRetrierFor(weatherTask, error);

        assertNotNull(retrier, error + " must be retried by IngestWeather");
        assertTrue(firstRetrierIndex(weatherTask, error) > 0, "the slow retrier comes after the service-error one");
        assertEquals(3, ((Number) retrier.get("MaxAttempts")).intValue());
        assertEquals(30, ((Number) retrier.get("IntervalSeconds")).intValue());
        assertEquals(2.0, ((Number) retrier.get("BackoffRate")).doubleValue());
    }

    @Test
    void ingestWeatherHasNoCatch() {
        // A Catch would swallow the failure; the execution must fail so the EventBridge rule sends the alert.
        assertFalse(weatherTask.containsKey("Catch"), "IngestWeather must not catch its errors");
    }

    @Test
    void ingestWeatherTransientOutageThenSuccessSucceeds() {
        int[] aemetAttempts = {0};
        Outcome outcome = run(input(), payload -> {
            if (isAemet(payload) && aemetAttempts[0]++ == 0) {
                throw new LambdaFailure(SOURCE_UNAVAILABLE);
            }
            return fakeIngestion(payload);
        });

        assertTrue(outcome.succeeded(), "one AEMET outage then success must succeed, failed with " + outcome.error());
        assertEquals(
                List.of(AEMET_PAYLOAD, AEMET_PAYLOAD),
                weatherCalls(outcome).stream().map(LambdaCall::payload).toList());
        assertEquals(1, outcome.lambdaCalls().size(), "the AEMET retry must not re-ingest REE");
    }

    // ================================================================ criterion 3: AEMET failure fails the execution

    @ParameterizedTest
    @CsvSource({
        SOURCE_UNAVAILABLE + ", 4",
        THROTTLING + ", 4",
        "Lambda.ServiceException, 7",
        SSM_PARAMETER_NOT_FOUND + ", 1",
        SSM_ACCESS_DENIED + ", 1",
        "java.lang.IllegalStateException, 1"
    })
    void aemetFailureFailsTheExecutionAfterItsRetries(String error, int expectedAttempts) {
        Outcome outcome = run(input("dates", List.of(SPRING_FORWARD, FALL_BACK)), aemetFailing(error));

        assertEquals("FAILED", outcome.status(), error + " on IngestWeather must fail the execution");
        assertEquals(error, outcome.error(), "the execution fails with the Lambda error (no Catch, no Fail rename)");
        assertEquals(expectedAttempts, weatherCalls(outcome).size(), "1 attempt + retries for " + error);
        assertTrue(
                weatherCalls(outcome).stream().allMatch(c -> AEMET_PAYLOAD.equals(c.payload())),
                "every attempt sends the same payload");
    }

    @ParameterizedTest
    @ValueSource(strings = {SOURCE_UNAVAILABLE, SSM_PARAMETER_NOT_FOUND})
    void aemetFailureComesAfterReeIngestedEveryDay(String error) {
        Outcome outcome = run(input("dates", List.of(SPRING_FORWARD, FALL_BACK)), aemetFailing(error));

        assertEquals("FAILED", outcome.status());
        assertEquals(
                List.of(SPRING_FORWARD, FALL_BACK),
                outcome.payloads().stream()
                        .map(p -> ((Map<?, ?>) p).get("date"))
                        .toList(),
                "REE is never blocked by AEMET");
        int firstWeatherSeq = weatherCalls(outcome).get(0).seq();
        assertTrue(outcome.lambdaCalls().stream().allMatch(c -> c.seq() < firstWeatherSeq));
    }

    @Test
    void aemetFailureComesAfterTheTransformAndInsightsOfEveryDay() {
        Outcome outcome = run(input("dates", List.of(FALL_BACK), "transform", true), aemetFailing(SOURCE_UNAVAILABLE));

        assertEquals("FAILED", outcome.status());
        assertEquals(2, outcome.jobRuns().size(), "both Spark jobs already ran");
        assertEquals(1, outcome.callsTo(insightsArn).size(), "the summary was already written");
        int firstWeatherSeq = weatherCalls(outcome).get(0).seq();
        assertTrue(outcome.jobRuns().stream().allMatch(j -> j.seq() < firstWeatherSeq));
        assertTrue(outcome.callsTo(insightsArn).stream().allMatch(c -> c.seq() < firstWeatherSeq));
    }

    @Test
    void reeFailureFailsBeforeAnyAemetCall() {
        // "after EachDay succeeds": a failed REE day stops the execution before IngestWeather.
        Outcome outcome =
                run(input("dates", List.of(SPRING_FORWARD)), reeFailing("java.lang.IllegalArgumentException"));

        assertEquals("FAILED", outcome.status());
        assertEquals(List.of(), weatherCalls(outcome), "no AEMET call after a failed EachDay");
    }

    @Test
    void ingestWeatherFailureReachesTheFailedExecutionsAlertRule() {
        // The existing path: no state catches errors, so the execution ends FAILED and the EventBridge rule on
        // FAILED executions sends it to the failure queue (PipelineFailureAlertingTest checks the rule).
        allStates(asl).forEach((name, state) -> assertFalse(state.containsKey("Catch"), name + " must not Catch"));
        Outcome outcome = run(input(), aemetFailing(SOURCE_UNAVAILABLE));
        assertEquals("FAILED", outcome.status(), "the execution status the alert rule matches");
    }

    // ================================================================ criterion 4: re-runs

    @Test
    void reRunSendsTheSameAemetPayload() {
        Map<String, Object> in = input("dates", List.of(FALL_BACK));

        Outcome first = run(in);
        Outcome second = run(in);

        assertTrue(first.succeeded() && second.succeeded());
        assertEquals(
                weatherCalls(first).stream().map(LambdaCall::payload).toList(),
                weatherCalls(second).stream().map(LambdaCall::payload).toList());
        assertEquals(
                List.of(AEMET_PAYLOAD),
                weatherCalls(second).stream().map(LambdaCall::payload).toList());
    }

    @Test
    void reRunOfTheScheduledInputSendsTheSameAemetPayload() {
        assertEquals(
                weatherCalls(run(input())).stream().map(LambdaCall::payload).toList(),
                weatherCalls(run(input())).stream().map(LambdaCall::payload).toList());
    }

    @Test
    void transformRunStillInvokesIngestWeatherOnceAfterAllTransformSteps() {
        Outcome outcome = run(input("dates", List.of(SPRING_FORWARD, FALL_BACK), "transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        List<LambdaCall> weather = weatherCalls(outcome);
        assertEquals(1, weather.size());
        assertEquals(AEMET_PAYLOAD, weather.get(0).payload());
        int weatherSeq = weather.get(0).seq();
        assertEquals(4, outcome.jobRuns().size(), "two jobs per day, none added for weather");
        for (JobRunCall job : outcome.jobRuns()) {
            assertTrue(job.seq() < weatherSeq, "every transform step runs before IngestWeather: " + job.state());
        }
        for (LambdaCall insights : outcome.callsTo(insightsArn)) {
            assertTrue(insights.seq() < weatherSeq, "every summary runs before IngestWeather");
        }
    }

    @Test
    void noTransformStepIsAddedForWeather() {
        Outcome outcome = run(input("dates", List.of(FALL_BACK), "transform", true));

        assertTrue(
                outcome.jobRuns().stream().allMatch(j -> j.mapIndex() != null),
                "every job run belongs to a day inside EachDay, none runs for weather");
        assertTrue(
                statesOfType(asl, "Task").stream()
                        .filter(t -> AslSimulator.isStartJobRunSync(t.get("Resource")))
                        .allMatch(statesInsideMaps(asl)::contains),
                "no EMR Serverless job outside the Map");
    }

    // ================================================================ criterion 5: path and invalid inputs

    @Test
    void scheduledRunPathEndsEachDayIngestWeatherDone() {
        Outcome outcome = run(input());

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        List<String> path = topLevelPath(outcome);
        assertEquals(
                List.of("EachDay", "IngestWeather", "Done"), path.subList(Math.max(0, path.size() - 3), path.size()));
    }

    @Test
    void transformDstDayPathEndsEachDayIngestWeatherDone() {
        Outcome outcome = run(input("dates", List.of(FALL_BACK), "transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        List<String> path = topLevelPath(outcome);
        assertEquals(
                List.of("EachDay", "IngestWeather", "Done"), path.subList(Math.max(0, path.size() - 3), path.size()));
    }

    @Test
    void emptyDatesFailsBeforeAnyLambdaCall() {
        Outcome outcome = run(input("dates", List.of()));

        assertEquals("FAILED", outcome.status());
        assertEquals("InvalidInput", outcome.error());
        assertEquals(List.of(), outcome.allLambdaCalls(), "no ingestion call at all, including no AEMET call");
        assertFalse(topLevelPath(outcome).contains("IngestWeather"));
    }

    @Test
    void nonBooleanTransformFailsBeforeAnyLambdaCall() {
        Map<String, Object> in = new HashMap<>();
        in.put("dates", List.of(FALL_BACK));
        in.put("transform", "true");

        Outcome outcome = run(in);

        assertEquals("FAILED", outcome.status());
        assertEquals("InvalidInput", outcome.error());
        assertEquals(List.of(), outcome.allLambdaCalls(), "no ingestion call at all, including no AEMET call");
        assertFalse(topLevelPath(outcome).contains("IngestWeather"));
    }

    @Test
    void nonListDatesFailsBeforeAnyLambdaCall() {
        Outcome outcome = run(input("dates", FALL_BACK));

        assertEquals("FAILED", outcome.status());
        assertEquals(List.of(), outcome.allLambdaCalls(), "no ingestion call at all, including no AEMET call");
    }

    // ================================================================ criterion 6 (docs, optional)

    @Test
    void infraClaudeMdDocumentsTheParameterRotationAndManualAemetBackfill() throws IOException {
        String doc = Files.readString(Path.of("CLAUDE.md")); // Surefire runs in infra/
        String compact = doc.replaceAll("\\s+", "");

        assertTrue(doc.contains("put-parameter"), "how to create the parameter before deploying");
        assertTrue(doc.contains("SecureString"), "the parameter is a SecureString");
        assertTrue(doc.contains("/spain-energy-lakehouse/aemet-api-key"), "the default parameter name");
        assertTrue(doc.contains("--overwrite") || doc.toLowerCase().contains("rotat"), "how to rotate the key");
        assertTrue(compact.contains("\"source\":\"aemet\""), "the manual AEMET invoke payload");
        assertTrue(doc.contains("aws lambda invoke"), "the manual one-day AEMET backfill invoke");
    }

    // ---------------------------------------------------------------- retrier helpers

    private static int firstRetrierIndex(Map<String, Object> task, String error) {
        return AslSimulator.firstMatching(InfraFixtures.asList(task.get("Retry")), error);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstRetrierFor(Map<String, Object> task, String error) {
        int i = firstRetrierIndex(task, error);
        return i < 0
                ? null
                : (Map<String, Object>) InfraFixtures.asList(task.get("Retry")).get(i);
    }
}
