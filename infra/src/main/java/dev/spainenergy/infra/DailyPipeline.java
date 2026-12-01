package dev.spainenergy.infra;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import software.amazon.awscdk.Duration;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.services.events.EventPattern;
import software.amazon.awscdk.services.events.Rule;
import software.amazon.awscdk.services.events.targets.SqsQueue;
import software.amazon.awscdk.services.iam.PolicyStatement;
import software.amazon.awscdk.services.lambda.IFunction;
import software.amazon.awscdk.services.s3.IBucket;
import software.amazon.awscdk.services.sqs.IQueue;
import software.amazon.awscdk.services.stepfunctions.Choice;
import software.amazon.awscdk.services.stepfunctions.Condition;
import software.amazon.awscdk.services.stepfunctions.CustomState;
import software.amazon.awscdk.services.stepfunctions.DefinitionBody;
import software.amazon.awscdk.services.stepfunctions.Fail;
import software.amazon.awscdk.services.stepfunctions.IChainable;
import software.amazon.awscdk.services.stepfunctions.JsonPath;
import software.amazon.awscdk.services.stepfunctions.Pass;
import software.amazon.awscdk.services.stepfunctions.RetryProps;
import software.amazon.awscdk.services.stepfunctions.StateMachine;
import software.amazon.awscdk.services.stepfunctions.StateMachineType;
import software.amazon.awscdk.services.stepfunctions.Succeed;
import software.amazon.awscdk.services.stepfunctions.TaskInput;
import software.amazon.awscdk.services.stepfunctions.tasks.LambdaInvoke;
import software.constructs.Construct;

/**
 * The daily pipeline as a Standard Step Functions state machine. Input (all optional):
 * {@code {"dates": ["YYYY-MM-DD", ...], "transform": true}}. With {@code transform}, each day then runs the two Spark
 * jobs on EMR Serverless (bronze to silver, silver to gold) and the insights Lambda (the day's LLM summary, #26). Without {@code dates} it ingests yesterday in Spain (the
 * ingestion Lambda default); {@code transform} defaults to false, because EMR Serverless runs only on explicit demo
 * runs (CLAUDE.md). Days run one at a time: every gold run commits to the shared dimensions (decided in #7).
 * After the days, {@code IngestWeather} ingests one day of AEMET weather (#35): today in Spain minus 5, the
 * ingestion Lambda's default, once per execution whatever the input.
 *
 * <p>Failed, timed-out and aborted executions go to the failure queue through EventBridge, not a {@code Catch}: a
 * {@code Catch} never sees a top-level timeout or an abort.
 * https://docs.aws.amazon.com/step-functions/latest/dg/concepts-error-handling.html
 */
public final class DailyPipeline extends Construct {

    /** Room for a backfill of several days, or a few days with the Spark job runs (infra/CLAUDE.md). */
    static final Duration EXECUTION_TIMEOUT = Duration.hours(2);

    /** Error of a {@code transform} request when the stack has no EMR Serverless application ({@code -c emr=false}). */
    static final String TRANSFORM_UNAVAILABLE = "TransformUnavailable";

    /**
     * Errors that need time to clear (throttling, REE down), retried slowly. Lambda service errors are retried fast
     * by the CDK default retrier, which comes first (decided in #9). A Java exception thrown by the handler is
     * reported under its fully qualified class name (unverified); a validation error ({@code
     * IllegalArgumentException}) is not retried.
     */
    static final List<String> SLOW_RETRY_ERRORS =
            List.of("Lambda.TooManyRequestsException", "dev.spainenergy.ingestion.ports.SourceUnavailableException");

    /**
     * Only Lambda throttling is retried slowly for insights. Its handler exceptions (incomplete day, Athena or Bedrock
     * failure) are not retried: the run fails and alerts; to redo only the summary, invoke the insights Lambda
     * alone with the date (infra/CLAUDE.md), not the whole day with the Spark jobs (decided in #26).
     */
    static final List<String> INSIGHTS_SLOW_RETRY_ERRORS = List.of("Lambda.TooManyRequestsException");

    static final String INVALID_INPUT = "InvalidInput";

    /**
     * Payload of {@code IngestWeather}: no date, so the ingestion Lambda takes today in Spain minus 5, the newest day
     * AEMET has published (#4). The same day on every run of a day, so a re-run overwrites the same key.
     */
    static final Map<String, Object> WEATHER_PAYLOAD = Map.of("source", "aemet");

    /** Service integration path; the ARN takes the stack partition, as the CDK task constructs do. */
    static final String START_JOB_RUN_SYNC = ":states:::emr-serverless:startJobRun.sync";
    /** Managed rule Step Functions creates for {@code .sync} EMR Serverless tasks (name from the AWS docs). */
    static final String SPARK_JOB_EVENTS_RULE = "StepFunctionsGetEventsForEMRServerlessJobRule";
    /** A day takes a few minutes (unverified until the first demo run); a stuck run stops here. */
    static final int JOB_TIMEOUT_MINUTES = 30;

    static final String SPARK_SUBMIT_SIZES = "--conf spark.driver.cores=1 --conf spark.driver.memory=3g"
            + " --conf spark.executor.cores=1 --conf spark.executor.memory=3g --conf spark.executor.instances=1"
            + " --conf spark.dynamicAllocation.enabled=false";

    static final List<String> FAILED_STATUSES = List.of("FAILED", "TIMED_OUT", "ABORTED");

    private final StateMachine stateMachine;

    public DailyPipeline(
            Construct scope,
            String id,
            IFunction ingestion,
            IFunction insights,
            IQueue failures,
            SparkJobs sparkJobs, // null when the stack has no EMR Serverless application (-c emr=false)
            IBucket lake) {
        super(scope, id);
        Objects.requireNonNull(ingestion, "ingestion");
        Objects.requireNonNull(insights, "insights");
        Objects.requireNonNull(failures, "failures");
        Objects.requireNonNull(lake, "lake");
        // The jobs take the bucket root as bronze root and Iceberg warehouse (table locations: BronzeToSilverJob).
        String lakeRoot = "s3://" + lake.getBucketName();

        // Defaults first, then the execution input on top (shallow merge: the input wins). A null date is the
        // ingestion Lambda's "yesterday in Spain". Built with an intrinsic because the CDK drops null list items
        // from a literal Result ([null] would synthesize as [] and run no day at all).
        Pass setDefaults = Pass.Builder.create(this, "SetDefaults")
                .comment("Defaults for an empty input: yesterday in Spain, no transform")
                .parameters(Map.of("dates.$", "States.StringToJson('[null]')", "transform", false))
                .resultPath("$.defaults")
                .build();
        Pass applyInput = Pass.Builder.create(this, "ApplyInput")
                .parameters(Map.of("config.$", "States.JsonMerge($.defaults, $$.Execution.Input, false)"))
                .outputPath("$.config")
                .build();

        LambdaInvoke ingest = LambdaInvoke.Builder.create(this, "Ingest")
                .comment("Ingest one Spanish day of REE data into bronze (same keys on re-runs)")
                .lambdaFunction(ingestion)
                .payload(TaskInput.fromObject(Map.of("date", JsonPath.stringAt("$.date"))))
                .payloadResponseOnly(true)
                // CDK default retrier for Lambda service errors: fast (2 s, x2, 6 retries), they clear quickly.
                .retryOnServiceExceptions(true)
                .resultPath("$.ingestion")
                .build();
        addSlowRetry(ingest);

        // Without EMR Serverless (`-c emr=false`, e.g. an account whose vCPU quota is 0: ADR-006, #33) a transform
        // request fails loudly instead of being skipped, so the alert says why no gold was written.
        IChainable transform;
        if (sparkJobs == null) {
            transform = Fail.Builder.create(this, TRANSFORM_UNAVAILABLE)
                    .error(TRANSFORM_UNAVAILABLE)
                    .cause("EMR Serverless is not deployed in this stack (-c emr=false): transform is unavailable")
                    .build();
        } else {
            // Bronze -> silver, then silver -> gold, for the date the ingestion resolved (#10). `.sync` waits for the
            // job
            // run to end; a failed or timed-out run fails the state, so the day and the execution fail and the
            // EventBridge rule below sends the alert. No Retry: a Spark failure is not transient, and every run costs.
            // https://docs.aws.amazon.com/step-functions/latest/dg/connect-emr-serverless.html
            CustomState bronzeToSilver = sparkJob(
                    "BronzeToSilver",
                    "dev.spainenergy.sparkjobs.BronzeToSilverJob",
                    "bronze-to-silver",
                    "'--bronze-root', '" + lakeRoot + "', ",
                    sparkJobs,
                    lakeRoot);
            CustomState silverToGold = sparkJob(
                    "SilverToGold",
                    "dev.spainenergy.sparkjobs.SilverToGoldJob",
                    "silver-to-gold",
                    "",
                    sparkJobs,
                    lakeRoot);
            // The summary stores no gold snapshot id, so every gold run for a day re-runs its summary (decided in #12).
            // The date is the Spanish day the ingestion resolved, never a UTC date; the same date overwrites the same
            // key.
            LambdaInvoke summarize = LambdaInvoke.Builder.create(this, "Insights")
                    .comment("Write the day's LLM summary from gold (same key on re-runs)")
                    .lambdaFunction(insights)
                    .payload(TaskInput.fromObject(Map.of("date", JsonPath.stringAt("$.ingestion.date"))))
                    .payloadResponseOnly(true)
                    .retryOnServiceExceptions(true)
                    .resultPath("$.insights")
                    .build();
            summarize.addRetry(RetryProps.builder()
                    .errors(INSIGHTS_SLOW_RETRY_ERRORS)
                    .interval(Duration.seconds(30))
                    .maxAttempts(3)
                    .backoffRate(2)
                    .build());
            transform = bronzeToSilver.next(silverToGold).next(summarize);
        }
        Pass skipTransform = Pass.Builder.create(this, "SkipTransform").build();
        Choice transformRequested = Choice.Builder.create(this, "TransformRequested")
                .build()
                .when(Condition.booleanEquals("$.transform", true), transform)
                .otherwise(skipTransform);

        software.amazon.awscdk.services.stepfunctions.Map days =
                software.amazon.awscdk.services.stepfunctions.Map.Builder.create(this, "EachDay")
                        .comment("One day at a time, in the given order; the first failure fails the execution")
                        .itemsPath("$.dates")
                        .itemSelector(Map.of(
                                "date", JsonPath.stringAt("$$.Map.Item.Value"),
                                "transform", JsonPath.stringAt("$.transform")))
                        .maxConcurrency(1)
                        // Nothing reads the per-day results; keeping them would grow toward the 256 KiB payload quota
                        // on long backfills (decided in #9).
                        .resultPath(JsonPath.DISCARD)
                        .build();
        days.itemProcessor(ingest.next(transformRequested));

        // Reject input that would otherwise succeed without doing anything (decided in #9). ASL has no IsArray:
        // a non-list `dates` fails with States.Runtime in CountDates, which still sends the alert.
        Pass countDates = Pass.Builder.create(this, "CountDates")
                .parameters(Map.of("value.$", "States.ArrayLength($.dates)"))
                .resultPath("$.dateCount")
                .build();
        Fail invalidInput = Fail.Builder.create(this, "InvalidInput")
                .error(INVALID_INPUT)
                .cause("Input must be {\"dates\": [\"YYYY-MM-DD\", ...] (at least one), \"transform\": true|false}")
                .build();
        Choice validInput = Choice.Builder.create(this, "ValidInput")
                .build()
                .when(Condition.not(Condition.isBoolean("$.transform")), invalidInput)
                .when(Condition.numberEquals("$.dateCount.value", 0), invalidInput)
                .otherwise(days);
        // AEMET weather after REE (#35), so an AEMET failure never blocks REE or the Spark jobs: it fails the execution
        // afterwards and sends the same alert. A pipeline step and not a second schedule: a schedule invokes the Lambda
        // asynchronously, and with async retries 0 and no destination a failure would go unnoticed. Same retriers as
        // Ingest (AEMET 429 and 5xx are SourceUnavailableException); SSM errors are not retried (#4).
        // Weather has no transform yet.
        LambdaInvoke ingestWeather = LambdaInvoke.Builder.create(this, "IngestWeather")
                .comment("Ingest one day of AEMET weather (today in Spain minus 5) into bronze (same key on re-runs)")
                .lambdaFunction(ingestion)
                .payload(TaskInput.fromObject(WEATHER_PAYLOAD))
                .payloadResponseOnly(true)
                .retryOnServiceExceptions(true)
                .resultPath(JsonPath.DISCARD)
                .build();
        addSlowRetry(ingestWeather);
        days.next(ingestWeather).next(Succeed.Builder.create(this, "Done").build());

        stateMachine = StateMachine.Builder.create(this, "StateMachine")
                .stateMachineType(StateMachineType.STANDARD)
                .definitionBody(DefinitionBody.fromChainable(
                        setDefaults.next(applyInput).next(countDates).next(validInput)))
                .timeout(EXECUTION_TIMEOUT)
                .build();
        if (sparkJobs != null) {
            grantSparkJobs(sparkJobs);
        }

        // Status change events are sent automatically for Standard workflows (best effort).
        // https://docs.aws.amazon.com/step-functions/latest/dg/eventbridge-integration.html
        Rule.Builder.create(this, "ExecutionFailed")
                .description("Daily pipeline execution failed, timed out or was aborted")
                .eventPattern(EventPattern.builder()
                        .source(List.of("aws.states"))
                        .detailType(List.of("Step Functions Execution Status Change"))
                        .detail(Map.of(
                                "status",
                                FAILED_STATUSES,
                                "stateMachineArn",
                                List.of(stateMachine.getStateMachineArn())))
                        .build())
                .targets(List.of(new SqsQueue(failures)))
                .build();
    }

    /** The slow retrier for throttling and source outages, after the CDK default one (decided in #9). */
    private static void addSlowRetry(LambdaInvoke task) {
        task.addRetry(RetryProps.builder()
                .errors(SLOW_RETRY_ERRORS)
                .interval(Duration.seconds(30))
                .maxAttempts(3)
                .backoffRate(2)
                .build());
    }

    /**
     * One {@code startJobRun.sync} task. CDK has no L2 task for EMR Serverless, so the state is written as ASL.
     * Small fixed sizes (driver and one executor, 1 vCPU and 3 GB + overhead each, so 4 GB workers): one day is a
     * few hundred rows. {@code ExecutionTimeoutMinutes} stops a stuck run, which would otherwise bill until the
     * execution timeout.
     */
    private CustomState sparkJob(
            String stateName,
            String mainClass,
            String runName,
            String extraArguments,
            SparkJobs sparkJobs,
            String lakeRoot) {
        Map<String, Object> sparkSubmit = Map.of(
                "EntryPoint",
                sparkJobs.jar().getS3ObjectUrl(),
                "EntryPointArguments.$",
                "States.Array('--date', $.ingestion.date, " + extraArguments + "'--catalog', 'glue', '--warehouse', '"
                        + lakeRoot + "')",
                "SparkSubmitParameters",
                "--class " + mainClass + " " + SPARK_SUBMIT_SIZES);
        Map<String, Object> parameters = Map.of(
                "ApplicationId", sparkJobs.applicationId(),
                "ExecutionRoleArn", sparkJobs.jobRole().getRoleArn(),
                "Name.$", "States.Format('" + runName + "-{}', $.ingestion.date)",
                "ExecutionTimeoutMinutes", JOB_TIMEOUT_MINUTES,
                "JobDriver", Map.of("SparkSubmit", sparkSubmit));
        return CustomState.Builder.create(this, stateName)
                .stateJson(Map.of(
                        "Type",
                        "Task",
                        "Comment",
                        "Spark job on EMR Serverless: " + mainClass,
                        "Resource",
                        "arn:" + Stack.of(this).getPartition() + START_JOB_RUN_SYNC,
                        "Parameters",
                        parameters,
                        // Kept under its own key, so the day keeps $.ingestion.date for the next job.
                        "ResultPath",
                        "$.jobs." + stateName))
                .build();
    }

    /**
     * What {@code startJobRun.sync} needs, as documented by AWS (static resources, no wildcards on the application).
     * Step Functions creates and uses the managed EventBridge rule to learn when the run ends.
     * https://docs.aws.amazon.com/step-functions/latest/dg/connect-emr-serverless.html
     */
    private void grantSparkJobs(SparkJobs sparkJobs) {
        Stack stack = Stack.of(this);
        stateMachine.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("StartSparkJobRuns")
                .actions(List.of("emr-serverless:StartJobRun"))
                .resources(List.of(sparkJobs.applicationArn()))
                .build());
        stateMachine.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("WatchSparkJobRuns")
                .actions(List.of("emr-serverless:GetJobRun", "emr-serverless:CancelJobRun"))
                .resources(List.of(sparkJobs.applicationArn() + "/jobruns/*"))
                .build());
        stateMachine.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("PassSparkJobRole")
                .actions(List.of("iam:PassRole"))
                .resources(List.of(sparkJobs.jobRole().getRoleArn()))
                .conditions(Map.of("StringEquals", Map.of("iam:PassedToService", "emr-serverless.amazonaws.com")))
                .build());
        stateMachine.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("SparkJobRunEvents")
                .actions(List.of("events:PutTargets", "events:PutRule", "events:DescribeRule"))
                .resources(List.of("arn:" + stack.getPartition() + ":events:" + stack.getRegion() + ":"
                        + stack.getAccount() + ":rule/" + SPARK_JOB_EVENTS_RULE))
                .build());
    }

    public StateMachine stateMachine() {
        return stateMachine;
    }
}
