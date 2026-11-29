package dev.spainenergy.infra;

import static dev.spainenergy.infra.AslSimulator.json;
import static dev.spainenergy.infra.InfraFixtures.ingestionFunctionId;
import static dev.spainenergy.infra.InfraFixtures.insightsFunctionId;
import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.sparkJarBucket;
import static dev.spainenergy.infra.InfraFixtures.sparkJarKey;
import static dev.spainenergy.infra.InfraFixtures.sparkRoleId;
import static dev.spainenergy.infra.StateMachineFixtures.allStates;
import static dev.spainenergy.infra.StateMachineFixtures.statesOfType;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.spainenergy.infra.AslSimulator.FakeEmrServerless;
import dev.spainenergy.infra.AslSimulator.JobRunCall;
import dev.spainenergy.infra.AslSimulator.JobRunFailure;
import dev.spainenergy.infra.AslSimulator.LambdaCall;
import dev.spainenergy.infra.AslSimulator.Outcome;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #10, criteria 3, 4 and 6: with {@code transform: true} each ingested day runs {@code BronzeToSilverJob}
 * then {@code SilverToGoldJob} on EMR Serverless ({@code startJobRun.sync}); a failed job fails the execution.
 *
 * <p>Checked structurally on the parsed ASL and by running it through {@link AslSimulator} with a fake ingestion
 * Lambda (same contract as in {@link DailyPipelineTest}) and a fake EMR Serverless whose job run outcome each test
 * injects (success, or a failure error).
 */
class TransformJobsTest {

    private static final String BRONZE_TO_SILVER = "dev.spainenergy.sparkjobs.BronzeToSilverJob";
    private static final String SILVER_TO_GOLD = "dev.spainenergy.sparkjobs.SilverToGoldJob";

    private static final String YESTERDAY_IN_SPAIN = "2026-11-27";
    private static final String SPRING_FORWARD = "2025-03-30"; // 23-hour day in Spain
    private static final String FALL_BACK = "2025-10-26"; // 25-hour day in Spain

    /**
     * What a failed, cancelled or timed-out (ExecutionTimeoutMinutes) job run reports through the {@code .sync}
     * integration: a task failure (unverified exact name; the run's final state is in the Cause). The second is a
     * StartJobRun API error (unverified name, Step Functions prefixes SDK errors with the service name).
     */
    private static final String JOB_RUN_FAILED = "States.TaskFailed";

    private static final String START_REJECTED = "EMRServerless.ValidationException";

    @TempDir
    static Path tempDir;

    private static LakehouseStack stack;
    private static Template template;
    private static String functionArn;
    private static String insightsArn;
    private static Map<String, Object> asl;
    private static String bucket;

    @BeforeAll
    static void synth() throws IOException {
        stack = InfraFixtures.synth(tempDir).lakehouse();
        template = Template.fromStack(stack);
        functionArn = "${" + ingestionFunctionId(template) + ".Arn}";
        insightsArn = "${" + insightsFunctionId(template) + ".Arn}";
        asl = StateMachineFixtures.definition(template);
        bucket = "s3://${" + onlyLogicalId(template, "AWS::S3::Bucket") + "}";
    }

    // ---------------------------------------------------------------- fakes and helpers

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
        return run(input, FakeEmrServerless.ALWAYS_SUCCEEDS);
    }

    private static Outcome run(Object input, FakeEmrServerless emr) {
        return new AslSimulator(asl, functionArn, TransformJobsTest::fakeIngestion, emr)
                .withLambda(insightsArn, InsightsPipelineTest::fakeInsights)
                .run(input);
    }

    /** A fake EMR Serverless where every run of {@code jobClass} fails with {@code error}, the rest succeed. */
    private static FakeEmrServerless failing(String jobClass, String error) {
        return parameters -> {
            if (jobClass.equals(jobClass(parameters))) {
                throw new JobRunFailure(error);
            }
            return FakeEmrServerless.ALWAYS_SUCCEEDS.startJobRunSync(parameters);
        };
    }

    private static Map<?, ?> sparkSubmit(Map<String, Object> parameters) {
        Map<?, ?> driver = (Map<?, ?>) parameters.get("JobDriver");
        assertNotNull(driver, "JobDriver missing: " + parameters);
        Map<?, ?> submit = (Map<?, ?>) driver.get("SparkSubmit");
        assertNotNull(submit, "JobDriver.SparkSubmit missing: " + parameters);
        return submit;
    }

    private static String jobClass(Map<String, Object> parameters) {
        Matcher m = Pattern.compile("--class\\s+(\\S+)")
                .matcher(String.valueOf(sparkSubmit(parameters).get("SparkSubmitParameters")));
        assertTrue(m.find(), "SparkSubmitParameters must name the job with --class: " + parameters);
        return m.group(1);
    }

    private static String jobClass(JobRunCall call) {
        return jobClass(call.parameters());
    }

    private static List<String> arguments(JobRunCall call) {
        Object args = sparkSubmit(call.parameters()).get("EntryPointArguments");
        assertTrue(args instanceof List<?>, "EntryPointArguments must be a list: " + args);
        return ((List<?>) args).stream().map(String::valueOf).toList();
    }

    /** {@code --flag value} pairs; fails on a dangling flag or a repeated one. */
    private static Map<String, String> flags(JobRunCall call) {
        List<String> args = arguments(call);
        assertEquals(0, args.size() % 2, "arguments must be --flag value pairs: " + args);
        Map<String, String> flags = new LinkedHashMap<>();
        for (int i = 0; i < args.size(); i += 2) {
            assertTrue(args.get(i).startsWith("--"), "expected a flag at " + i + ": " + args);
            assertEquals(null, flags.put(args.get(i), args.get(i + 1)), "repeated flag " + args.get(i) + ": " + args);
        }
        return flags;
    }

    private static Map<String, String> bronzeToSilverFlags(String date) {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("--date", date);
        expected.put("--bronze-root", bucket);
        expected.put("--catalog", "glue");
        expected.put("--warehouse", bucket);
        return expected;
    }

    private static Map<String, String> silverToGoldFlags(String date) {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("--date", date);
        expected.put("--catalog", "glue");
        expected.put("--warehouse", bucket);
        return expected;
    }

    private static List<String> jobSequence(Outcome outcome) {
        List<String> sequence = new ArrayList<>();
        for (JobRunCall call : outcome.jobRuns()) {
            sequence.add(jobClass(call) + " " + flags(call).get("--date"));
        }
        return sequence;
    }

    private static List<Map<String, Object>> jobStates() {
        return statesOfType(asl, "Task").stream()
                .filter(t -> AslSimulator.isStartJobRunSync(t.get("Resource")))
                .toList();
    }

    // ================================================================ criterion 3

    @Test
    void transformTrueRunsBronzeToSilverThenSilverToGoldForTheIngestedDay() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD), "transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(
                List.of(BRONZE_TO_SILVER + " " + SPRING_FORWARD, SILVER_TO_GOLD + " " + SPRING_FORWARD),
                jobSequence(outcome));
    }

    @Test
    void bothJobsUseTheStartJobRunSyncIntegration() {
        List<Map<String, Object>> jobs = jobStates();

        assertEquals(2, jobs.size(), "expected exactly two EMR Serverless job states: " + jobs);
        List<String> classes =
                jobs.stream().map(s -> jobClass(castParameters(s))).sorted().toList();
        assertEquals(List.of(BRONZE_TO_SILVER, SILVER_TO_GOLD), classes);
        for (Map<String, Object> job : jobs) {
            // The stack partition, like every other ARN in the stack (decided in #10), not a literal "aws".
            String resource = String.valueOf(job.get("Resource"));
            assertEquals(
                    "arn:${AWS::Partition}:states:::emr-serverless:startJobRun.sync",
                    resource,
                    "must wait for the job run (.sync) in the stack partition");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castParameters(Map<String, Object> state) {
        // Structural reading: SparkSubmitParameters is a plain value, no ".$" expression.
        Map<String, Object> p = (Map<String, Object>) state.get("Parameters");
        assertNotNull(p, "the job state needs Parameters: " + state);
        return p;
    }

    @Test
    void bronzeToSilverGetsDateBronzeRootGlueCatalogAndWarehouse() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD), "transform", true));
        JobRunCall job = outcome.jobRuns().get(0);

        assertEquals(BRONZE_TO_SILVER, jobClass(job));
        assertEquals(bronzeToSilverFlags(SPRING_FORWARD), flags(job));
    }

    @Test
    void silverToGoldGetsDateGlueCatalogAndWarehouseWithoutBronzeRoot() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD), "transform", true));
        JobRunCall job = outcome.jobRuns().get(1);

        assertEquals(SILVER_TO_GOLD, jobClass(job));
        assertEquals(silverToGoldFlags(SPRING_FORWARD), flags(job));
    }

    @Test
    void jobsGetTheDateResolvedByIngestionWhenTheInputHasNoDates() {
        // With {"transform": true} only the Lambda knows the date (yesterday in Spain).
        Outcome outcome = run(json("transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(
                List.of(BRONZE_TO_SILVER + " " + YESTERDAY_IN_SPAIN, SILVER_TO_GOLD + " " + YESTERDAY_IN_SPAIN),
                jobSequence(outcome));
    }

    @Test
    void dstDaysEachRunBothJobsForTheirOwnDateInOrder() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD, FALL_BACK), "transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(
                List.of(
                        BRONZE_TO_SILVER + " " + SPRING_FORWARD,
                        SILVER_TO_GOLD + " " + SPRING_FORWARD,
                        BRONZE_TO_SILVER + " " + FALL_BACK,
                        SILVER_TO_GOLD + " " + FALL_BACK),
                jobSequence(outcome));
        assertEquals(bronzeToSilverFlags(FALL_BACK), flags(outcome.jobRuns().get(2)));
        assertEquals(silverToGoldFlags(FALL_BACK), flags(outcome.jobRuns().get(3)));
    }

    @Test
    void jobsRunAfterTheirDayIsIngestedAndBeforeTheNextDay() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD, FALL_BACK), "transform", true));
        List<LambdaCall> ingestions = outcome.lambdaCalls();

        assertEquals(2, ingestions.size());
        for (JobRunCall job : outcome.jobRuns()) {
            int day = job.mapIndex();
            assertTrue(job.seq() > ingestions.get(day).seq(), "day " + day + " jobs must start after its ingestion");
            if (day + 1 < ingestions.size()) {
                assertTrue(
                        job.seq() < ingestions.get(day + 1).seq(), "day " + day + " jobs must end before the next day");
            }
        }
    }

    @Test
    void transformFalseRunsNoJob() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD, FALL_BACK), "transform", false));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(2, outcome.lambdaCalls().size());
        assertEquals(List.of(), outcome.jobRuns(), "transform: false must not start any job run");
    }

    @Test
    void emptyInputAndDatesWithoutTransformRunNoJob() {
        assertEquals(List.of(), run(json()).jobRuns(), "the daily {} run must not start EMR Serverless");
        assertEquals(List.of(), run(json("dates", List.of(FALL_BACK))).jobRuns(), "transform defaults to false");
    }

    @Test
    void bothJobsRunOnTheLakehouseApplicationWithTheSparkJobRole() {
        String app = onlyLogicalId(template, "AWS::EMRServerless::Application");
        String roleArn = "${" + sparkRoleId(template) + ".Arn}";
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD), "transform", true));

        assertEquals(2, outcome.jobRuns().size());
        for (JobRunCall job : outcome.jobRuns()) {
            String applicationId = String.valueOf(job.parameters().get("ApplicationId"));
            assertTrue(
                    applicationId.equals("${" + app + ".ApplicationId}") || applicationId.equals("${" + app + "}"),
                    "ApplicationId must be the stack's application: " + applicationId);
            assertEquals(roleArn, job.parameters().get("ExecutionRoleArn"), "jobs must run as SparkJobRole");
        }
    }

    @Test
    void bothJobsRunTheSparkJarAsset() {
        String entryPoint = "s3://" + sparkJarBucket(stack) + "/" + sparkJarKey(stack);
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD), "transform", true));

        for (JobRunCall job : outcome.jobRuns()) {
            assertEquals(entryPoint, sparkSubmit(job.parameters()).get("EntryPoint"), "EntryPoint of " + job.state());
        }
    }

    // ================================================================ criterion 4

    @ParameterizedTest
    @ValueSource(strings = {JOB_RUN_FAILED, START_REJECTED})
    void failedBronzeToSilverFailsTheExecutionAndSilverToGoldNeverRuns(String error) {
        Outcome outcome =
                run(json("dates", List.of(SPRING_FORWARD), "transform", true), failing(BRONZE_TO_SILVER, error));

        assertEquals("FAILED", outcome.status(), "a failed bronze -> silver must fail the execution");
        assertEquals(error, outcome.error());
        assertFalse(
                outcome.jobRuns().stream().anyMatch(j -> SILVER_TO_GOLD.equals(jobClass(j))),
                "silver -> gold must never run after a failed bronze -> silver: " + jobSequence(outcome));
    }

    @Test
    void failedSilverToGoldFailsTheExecution() {
        Outcome outcome =
                run(json("dates", List.of(SPRING_FORWARD), "transform", true), failing(SILVER_TO_GOLD, JOB_RUN_FAILED));

        assertEquals("FAILED", outcome.status());
        assertEquals(JOB_RUN_FAILED, outcome.error());
    }

    @Test
    void failedJobStopsTheRunBeforeLaterDays() {
        Outcome outcome = run(
                json("dates", List.of(SPRING_FORWARD, FALL_BACK), "transform", true),
                failing(BRONZE_TO_SILVER, JOB_RUN_FAILED));

        assertEquals("FAILED", outcome.status());
        assertEquals(1, outcome.lambdaCalls().size(), "the next day must not be ingested after a failed job");
        assertTrue(
                outcome.jobRuns().stream().allMatch(j -> j.mapIndex() == 0),
                jobSequence(outcome).toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {JOB_RUN_FAILED, START_REJECTED})
    void failedJobRunIsNotRetried(String error) {
        // Decided in #10 (infra/CLAUDE.md): a failed or timed-out job run fails the execution, with no retry.
        Outcome outcome =
                run(json("dates", List.of(SPRING_FORWARD), "transform", true), failing(BRONZE_TO_SILVER, error));

        assertEquals(1, outcome.jobRuns().size(), "bronze -> silver must be started once: " + jobSequence(outcome));
    }

    @Test
    void jobStatesHaveNoCatchSoTheFailureReachesTheExecution() {
        // A Catch would turn a failed day into a SUCCEEDED execution and the FAILED-status alert would not fire.
        allStates(asl).forEach((name, state) -> assertFalse(state.containsKey("Catch"), name + " must not Catch"));
    }

    @Test
    void failedExecutionStatusIsOneTheAlertRuleMatches() {
        Outcome outcome = run(
                json("dates", List.of(SPRING_FORWARD), "transform", true), failing(BRONZE_TO_SILVER, JOB_RUN_FAILED));
        List<Object> statuses = new ArrayList<>();
        template.findResources("AWS::Events::Rule").forEach((id, res) -> {
            Object pattern = props(res).get("EventPattern");
            if (pattern instanceof Map<?, ?> p
                    && InfraFixtures.asList(p.get("source")).contains("aws.states")) {
                statuses.addAll(InfraFixtures.asList(((Map<?, ?>) p.get("detail")).get("status")));
            }
        });

        assertTrue(
                statuses.contains(outcome.status()), "the alert rule must match " + outcome.status() + ": " + statuses);
    }

    @Test
    void everyJobRunHasTheExecutionTimeout() {
        for (Map<String, Object> job : jobStates()) {
            Object timeout = castParameters(job).get("ExecutionTimeoutMinutes");
            assertTrue(timeout instanceof Number, "ExecutionTimeoutMinutes must be a literal number: " + job);
            assertEquals(DailyPipeline.JOB_TIMEOUT_MINUTES, ((Number) timeout).intValue());
        }
        assertTrue(DailyPipeline.JOB_TIMEOUT_MINUTES > 0, "the job timeout must be positive");
    }

    @Test
    void bothJobTimeoutsOfOneDayFitInTheExecutionTimeout() {
        // Otherwise a stuck job would end as an execution TIMED_OUT instead of a clear job failure.
        int executionSeconds = ((Number) asl.get("TimeoutSeconds")).intValue();

        assertTrue(
                2 * DailyPipeline.JOB_TIMEOUT_MINUTES * 60 < executionSeconds,
                "two job timeouts must fit in the execution timeout of " + executionSeconds + " s");
        // StartJobRun: BATCH job runs accept at most 10080 minutes, and 0 is no longer supported.
        // https://docs.aws.amazon.com/emr-serverless/latest/APIReference/API_StartJobRun.html
        assertTrue(DailyPipeline.JOB_TIMEOUT_MINUTES <= 10080, "over the BATCH maximum of 10080 minutes");
    }

    // ================================================================ request shape (decided in #10)

    // AslSimulator ignores unknown keys, so a misspelled one would only fail on deploy or in the demo. Adding a key
    // (ClientToken, for example) means updating this test on purpose.
    @Test
    void jobStatesSendExactlyTheDocumentedParameters() {
        for (Map<String, Object> job : jobStates()) {
            Map<String, Object> parameters = castParameters(job);
            assertEquals(
                    Set.of("ApplicationId", "ExecutionRoleArn", "Name.$", "ExecutionTimeoutMinutes", "JobDriver"),
                    parameters.keySet(),
                    "Parameters of " + job);
            Map<?, ?> driver = (Map<?, ?>) parameters.get("JobDriver");
            assertEquals(Set.of("SparkSubmit"), driver.keySet(), "JobDriver of " + job);
            assertEquals(
                    Set.of("EntryPoint", "EntryPointArguments.$", "SparkSubmitParameters"),
                    ((Map<?, ?>) driver.get("SparkSubmit")).keySet(),
                    "JobDriver.SparkSubmit of " + job);
        }
    }

    @Test
    void jobRunNamesFitTheStartJobRunConstraintsAndNameTheDay() {
        // StartJobRun name: length 1 to 256, pattern .*\S.* (the API reference page).
        Outcome outcome = run(json("dates", List.of(FALL_BACK), "transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        for (JobRunCall job : outcome.jobRuns()) {
            String name = String.valueOf(job.parameters().get("Name"));
            assertTrue(name.length() >= 1 && name.length() <= 256, "name length: " + name);
            assertTrue(name.matches(".*\\S.*"), "name must not be blank: " + name);
            assertTrue(name.endsWith("-" + FALL_BACK), "the name must end with the day: " + name);
        }
        assertEquals(
                2,
                outcome.jobRuns().stream()
                        .map(j -> j.parameters().get("Name"))
                        .distinct()
                        .count(),
                "the two jobs of a day need different names");
    }

    // ================================================================ criterion 6 (re-runs)

    // The real guarantee (no duplicates in gold) is MERGE INTO in spark-jobs, covered by SilverToGoldJobTest. Here:
    // the pipeline adds nothing run-specific to the job arguments, so a re-run asks for exactly the same work.
    @Test
    void reRunningTheSameDayStartsTheSameTwoJobsWithTheSameArguments() {
        Map<String, Object> input = json("dates", List.of(FALL_BACK), "transform", true);

        Outcome first = run(input);
        Outcome second = run(input);

        assertTrue(first.succeeded() && second.succeeded());
        assertEquals(2, second.jobRuns().size(), "a re-run must start the two jobs once each");
        for (int i = 0; i < 2; i++) {
            JobRunCall a = first.jobRuns().get(i);
            JobRunCall b = second.jobRuns().get(i);
            assertEquals(jobClass(a), jobClass(b));
            assertEquals(arguments(a), arguments(b), "same day, same job arguments");
            assertEquals(a.parameters().get("ApplicationId"), b.parameters().get("ApplicationId"));
            assertEquals(sparkSubmit(a.parameters()), sparkSubmit(b.parameters()));
        }
    }

    @Test
    void sameDayTwiceInOneExecutionRunsTheSameJobsTwice() {
        Outcome outcome = run(json("dates", List.of(SPRING_FORWARD, SPRING_FORWARD), "transform", true));

        assertTrue(outcome.succeeded(), "failed with " + outcome.error());
        assertEquals(4, outcome.jobRuns().size());
        assertEquals(
                arguments(outcome.jobRuns().get(0)), arguments(outcome.jobRuns().get(2)));
        assertEquals(
                arguments(outcome.jobRuns().get(1)), arguments(outcome.jobRuns().get(3)));
    }
}
