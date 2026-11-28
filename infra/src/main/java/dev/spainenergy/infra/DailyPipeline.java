package dev.spainenergy.infra;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import software.amazon.awscdk.Duration;
import software.amazon.awscdk.services.events.EventPattern;
import software.amazon.awscdk.services.events.Rule;
import software.amazon.awscdk.services.events.targets.SqsQueue;
import software.amazon.awscdk.services.lambda.IFunction;
import software.amazon.awscdk.services.sqs.IQueue;
import software.amazon.awscdk.services.stepfunctions.Choice;
import software.amazon.awscdk.services.stepfunctions.Condition;
import software.amazon.awscdk.services.stepfunctions.DefinitionBody;
import software.amazon.awscdk.services.stepfunctions.Fail;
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
 * {@code {"dates": ["YYYY-MM-DD", ...], "transform": true}}. Without {@code dates} it ingests yesterday in Spain (the
 * ingestion Lambda default); {@code transform} defaults to false, because EMR Serverless runs only on explicit demo
 * runs (CLAUDE.md). Days run one at a time: every gold run commits to the shared dimensions (decided in #7).
 *
 * <p>Failed, timed-out and aborted executions go to the failure queue through EventBridge, not a {@code Catch}: a
 * {@code Catch} never sees a top-level timeout or an abort.
 * https://docs.aws.amazon.com/step-functions/latest/dg/concepts-error-handling.html
 */
public final class DailyPipeline extends Construct {

    /** Room for a backfill of several days and, from #10, the Spark job runs. */
    static final Duration EXECUTION_TIMEOUT = Duration.hours(2);

    /**
     * Errors that need time to clear (throttling, REE down), retried slowly. Lambda service errors are retried fast
     * by the CDK default retrier, which comes first (decided in #9). A Java exception thrown by the handler is
     * reported under its fully qualified class name (unverified); a validation error ({@code
     * IllegalArgumentException}) is not retried.
     */
    static final List<String> SLOW_RETRY_ERRORS =
            List.of("Lambda.TooManyRequestsException", "dev.spainenergy.ingestion.ports.SourceUnavailableException");

    static final String INVALID_INPUT = "InvalidInput";

    static final List<String> FAILED_STATUSES = List.of("FAILED", "TIMED_OUT", "ABORTED");

    private final StateMachine stateMachine;

    public DailyPipeline(Construct scope, String id, IFunction ingestion, IQueue failures) {
        super(scope, id);
        Objects.requireNonNull(ingestion, "ingestion");
        Objects.requireNonNull(failures, "failures");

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
        ingest.addRetry(RetryProps.builder()
                .errors(SLOW_RETRY_ERRORS)
                .interval(Duration.seconds(30))
                .maxAttempts(3)
                .backoffRate(2)
                .build());

        // Placeholder until #10 runs bronze -> silver -> gold on EMR Serverless for the date ingestion resolved.
        Pass transform = Pass.Builder.create(this, "Transform")
                .comment("Placeholder: #10 replaces it with the Spark job runs")
                .parameters(Map.of("date", JsonPath.stringAt("$.ingestion.date")))
                .build();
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
        days.next(Succeed.Builder.create(this, "Done").build());

        stateMachine = StateMachine.Builder.create(this, "StateMachine")
                .stateMachineType(StateMachineType.STANDARD)
                .definitionBody(DefinitionBody.fromChainable(
                        setDefaults.next(applyInput).next(countDates).next(validInput)))
                .timeout(EXECUTION_TIMEOUT)
                .build();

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

    public StateMachine stateMachine() {
        return stateMachine;
    }
}
