package dev.spainenergy.infra;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import software.amazon.awscdk.Duration;
import software.amazon.awscdk.RemovalPolicy;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.TimeZone;
import software.amazon.awscdk.services.cloudwatch.Alarm;
import software.amazon.awscdk.services.cloudwatch.ComparisonOperator;
import software.amazon.awscdk.services.cloudwatch.MetricOptions;
import software.amazon.awscdk.services.cloudwatch.TreatMissingData;
import software.amazon.awscdk.services.cloudwatch.actions.SnsAction;
import software.amazon.awscdk.services.glue.CfnDatabase;
import software.amazon.awscdk.services.iam.PolicyStatement;
import software.amazon.awscdk.services.iam.Role;
import software.amazon.awscdk.services.iam.ServicePrincipal;
import software.amazon.awscdk.services.lambda.Architecture;
import software.amazon.awscdk.services.lambda.Code;
import software.amazon.awscdk.services.lambda.Function;
import software.amazon.awscdk.services.lambda.Runtime;
import software.amazon.awscdk.services.logs.LogGroup;
import software.amazon.awscdk.services.logs.RetentionDays;
import software.amazon.awscdk.services.s3.BlockPublicAccess;
import software.amazon.awscdk.services.s3.Bucket;
import software.amazon.awscdk.services.s3.BucketEncryption;
import software.amazon.awscdk.services.s3.LifecycleRule;
import software.amazon.awscdk.services.scheduler.CronOptionsWithTimezone;
import software.amazon.awscdk.services.scheduler.Schedule;
import software.amazon.awscdk.services.scheduler.ScheduleExpression;
import software.amazon.awscdk.services.scheduler.ScheduleTargetInput;
import software.amazon.awscdk.services.scheduler.targets.ScheduleTargetBaseProps;
import software.amazon.awscdk.services.scheduler.targets.StepFunctionsStartExecution;
import software.amazon.awscdk.services.sns.Topic;
import software.amazon.awscdk.services.sns.subscriptions.EmailSubscription;
import software.amazon.awscdk.services.sqs.Queue;
import software.constructs.Construct;

/**
 * The lake: one S3 bucket ({@code bronze/}, {@code silver/}, {@code gold/}), the Glue databases, the REE ingestion
 * Lambda, the daily pipeline (Step Functions), the Spark jobs (EMR Serverless application, jar, role) and the failure path (SQS dead-letter queue, alarm, SNS email).
 * Cost rules from CLAUDE.md: no VPC, 7-day log retention, no Glue jobs.
 */
public final class LakehouseStack extends Stack {

    static final List<String> DATABASES = List.of("silver", "gold");
    static final String INGESTION_HANDLER = "dev.spainenergy.ingestion.adapters.in.IngestionHandler::handleRequest";
    /**
     * Datasets are fetched one after another, each up to 40 s (10 s connect + 30 s hard deadline, #3), so 120 s
     * covers 2-3 datasets. Raise it when {@code ReeDataset} or AEMET (#4) add requests (decided in #5). Billing is
     * by actual duration, so a higher limit costs nothing.
     */
    static final Duration INGESTION_TIMEOUT = Duration.seconds(120);

    private final Bucket bucket;
    private final Function ingestion;
    private final Role sparkJobRole;
    private final SparkJobs sparkJobs;
    private final Queue failures;
    private final Topic alerts;
    private final DailyPipeline pipeline;

    public LakehouseStack(
            Construct scope, String id, StackProps props, String alertEmail, Path ingestionJar, Path sparkJobsJar) {
        super(scope, id, props);

        // Retained on stack deletion: losing bronze would lose history the API may not serve again.
        bucket = Bucket.Builder.create(this, "LakeBucket")
                .blockPublicAccess(BlockPublicAccess.BLOCK_ALL)
                .enforceSsl(true)
                .encryption(BucketEncryption.S3_MANAGED)
                .removalPolicy(RemovalPolicy.RETAIN)
                // Parts of a failed multipart upload are billed but invisible in listings (decided in #5).
                // https://docs.aws.amazon.com/AmazonS3/latest/userguide/mpu-abort-incomplete-mpu-lifecycle-config.html
                .lifecycleRules(List.of(LifecycleRule.builder()
                        .id("abort-incomplete-multipart-uploads")
                        .abortIncompleteMultipartUploadAfter(Duration.days(1))
                        .build()))
                .build();

        // The jobs never create databases (decided in #6): CDK owns them. Retained like the bucket, so a stack
        // deletion never leaves the Iceberg data without its catalog (decided in #5); a later redeploy needs the
        // databases deleted by hand or brought back with `cdk import`.
        for (String name : DATABASES) {
            CfnDatabase database = CfnDatabase.Builder.create(this, capitalize(name) + "Database")
                    .catalogId(getAccount())
                    .databaseInput(CfnDatabase.DatabaseInputProperty.builder()
                            .name(name)
                            .locationUri(bucket.s3UrlForObject(name))
                            .build())
                    .build();
            database.applyRemovalPolicy(RemovalPolicy.RETAIN);
        }

        failures = Queue.Builder.create(this, "FailureQueue")
                .retentionPeriod(Duration.days(14))
                .enforceSsl(true)
                .build();
        alerts = Topic.Builder.create(this, "AlertTopic").build();
        alerts.addSubscription(new EmailSubscription(alertEmail));
        // Messages sent, not visible: an alarm on visible messages stays in ALARM while one failure sits in the
        // queue, and CloudWatch only notifies on state changes, so later failures would send no email (decided
        // in #5). Scheduler and the pipeline's EventBridge rule send to the queue directly, so NumberOfMessagesSent
        // counts them (unverified for both).
        // https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-available-cloudwatch-metrics.html
        Alarm alarm = Alarm.Builder.create(this, "FailureAlarm")
                .alarmDescription("The daily pipeline failed: read the messages in the failure queue")
                .metric(failures.metricNumberOfMessagesSent(MetricOptions.builder()
                        .period(Duration.minutes(5))
                        .statistic("Sum")
                        .build()))
                .threshold(1)
                .evaluationPeriods(1)
                .comparisonOperator(ComparisonOperator.GREATER_THAN_OR_EQUAL_TO_THRESHOLD)
                .treatMissingData(TreatMissingData.NOT_BREACHING)
                .build();
        alarm.addAlarmAction(new SnsAction(alerts));

        LogGroup ingestionLogs = LogGroup.Builder.create(this, "IngestionLogs")
                .retention(RetentionDays.ONE_WEEK)
                .removalPolicy(RemovalPolicy.DESTROY)
                .build();
        // No VPC on purpose: a NAT Gateway would cost ~30 USD/month.
        ingestion = Function.Builder.create(this, "IngestionFunction")
                .description("Pulls one Spanish day of REE demand into the bronze prefix")
                .runtime(Runtime.JAVA_21)
                .architecture(Architecture.ARM_64)
                .handler(INGESTION_HANDLER)
                .code(Code.fromAsset(ingestionJar.toString()))
                .memorySize(512)
                .timeout(INGESTION_TIMEOUT)
                .environment(Map.of("BUCKET_NAME", bucket.getBucketName()))
                .logGroup(ingestionLogs)
                // Invoked synchronously by the state machine, which owns retries and failure alerts (#9). Async
                // retries explicitly off: Lambda's default (2) would retry a stray async call outside the pipeline.
                .retryAttempts(0)
                .build();
        ingestion.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("WriteBronze")
                .actions(List.of("s3:PutObject"))
                .resources(List.of(bucket.arnForObjects("bronze/*")))
                .build());

        sparkJobRole = createSparkJobRole();
        sparkJobs = new SparkJobs(this, "SparkJobs", sparkJobsJar, sparkJobRole);
        pipeline = new DailyPipeline(this, "DailyPipeline", ingestion, failures, sparkJobs, bucket);

        // EventBridge Scheduler evaluates the cron in Europe/Madrid, so 06:00 stays 06:00 local on DST days.
        // It only starts the execution: failures inside it reach the queue through the pipeline's EventBridge rule;
        // executions the schedule cannot start go from the schedule to the same queue.
        Schedule.Builder.create(this, "DailyIngestion")
                .description("Run the daily pipeline for yesterday (Spain) every day at 06:00 Europe/Madrid")
                .schedule(ScheduleExpression.cron(CronOptionsWithTimezone.builder()
                        .minute("0")
                        .hour("6")
                        .timeZone(TimeZone.EUROPE_MADRID)
                        .build()))
                .target(new StepFunctionsStartExecution(
                        pipeline.stateMachine(),
                        ScheduleTargetBaseProps.builder()
                                // Empty input: the pipeline defaults to yesterday in Spain, no transform.
                                .input(ScheduleTargetInput.fromObject(Map.of()))
                                .retryAttempts(2)
                                .maxEventAge(Duration.hours(1))
                                .deadLetterQueue(failures)
                                .build()))
                .build();
    }

    /**
     * Role for the Spark jobs on EMR Serverless ({@link SparkJobs}): read bronze, read and write silver and gold, Glue
     * table actions on the two databases only. No database create or delete. Reading the jar is added by {@link
     * SparkJobs}.
     */
    private Role createSparkJobRole() {
        Role role = Role.Builder.create(this, "SparkJobRole")
                .description("Spark jobs (EMR Serverless): bronze to silver to gold on Iceberg")
                .assumedBy(new ServicePrincipal("emr-serverless.amazonaws.com"))
                .build();
        role.addToPolicy(PolicyStatement.Builder.create()
                .sid("ReadBronze")
                .actions(List.of("s3:GetObject"))
                .resources(List.of(bucket.arnForObjects("bronze/*")))
                .build());
        role.addToPolicy(PolicyStatement.Builder.create()
                .sid("ReadWriteIceberg")
                // AbortMultipartUpload lets Iceberg's S3FileIO clean up a failed upload right away.
                .actions(List.of("s3:GetObject", "s3:PutObject", "s3:DeleteObject", "s3:AbortMultipartUpload"))
                .resources(List.of(bucket.arnForObjects("silver/*"), bucket.arnForObjects("gold/*")))
                .build());
        role.addToPolicy(PolicyStatement.Builder.create()
                .sid("ListLakePrefixes")
                .actions(List.of("s3:ListBucket"))
                .resources(List.of(bucket.getBucketArn()))
                .conditions(Map.of("StringLike", Map.of("s3:prefix", List.of("bronze/*", "silver/*", "gold/*"))))
                .build());
        String catalog = "arn:" + getPartition() + ":glue:" + getRegion() + ":" + getAccount();
        role.addToPolicy(PolicyStatement.Builder.create()
                .sid("GlueTables")
                .actions(List.of(
                        "glue:GetDatabase", "glue:GetTable", "glue:GetTables", "glue:CreateTable", "glue:UpdateTable"))
                .resources(List.of(
                        catalog + ":catalog",
                        catalog + ":database/silver",
                        catalog + ":database/gold",
                        catalog + ":table/silver/*",
                        catalog + ":table/gold/*"))
                .build());
        return role;
    }

    private static String capitalize(String s) {
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    public Bucket bucket() {
        return bucket;
    }

    public Function ingestion() {
        return ingestion;
    }

    public Role sparkJobRole() {
        return sparkJobRole;
    }

    public SparkJobs sparkJobs() {
        return sparkJobs;
    }

    public DailyPipeline pipeline() {
        return pipeline;
    }

    public Queue failures() {
        return failures;
    }

    public Topic alerts() {
        return alerts;
    }
}
