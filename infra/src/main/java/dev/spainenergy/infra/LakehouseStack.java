package dev.spainenergy.infra;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import software.amazon.awscdk.Duration;
import software.amazon.awscdk.RemovalPolicy;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.TimeZone;
import software.amazon.awscdk.services.athena.CfnNamedQuery;
import software.amazon.awscdk.services.athena.CfnWorkGroup;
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
 * The lake: one S3 bucket ({@code bronze/}, {@code silver/}, {@code gold/}), the Glue databases, the ingestion
 * Lambda (REE and AEMET), the daily pipeline (Step Functions), the Spark jobs (EMR Serverless application, jar, role), the insights
 * Lambda (daily LLM summary) with its Athena workgroup and example queries, and the failure path (SQS dead-letter
 * queue, alarm, SNS email).
 * Cost rules from CLAUDE.md: no VPC, 7-day log retention, no Glue jobs.
 */
public final class LakehouseStack extends Stack {

    static final List<String> DATABASES = List.of("silver", "gold");
    static final String INGESTION_HANDLER = "dev.spainenergy.ingestion.adapters.in.IngestionHandler::handleRequest";
    /**
     * Datasets are fetched one after another, each up to 40 s (10 s connect + 30 s hard deadline, #3), so 120 s
     * covers 2-3 datasets. Raise it when {@code ReeDataset} adds requests (decided in #5). An AEMET invocation is
     * SSM (at most 10 s) + 2 x 30 s + S3, and each invocation runs one source (#4, #35). Billing is by actual
     * duration, so a higher limit costs nothing.
     */
    static final Duration INGESTION_TIMEOUT = Duration.seconds(120);

    static final String INSIGHTS_HANDLER = "dev.spainenergy.insights.adapters.in.InsightsHandler::handleRequest";
    /**
     * Worst case of one invocation is ~2 min: ~60 s of Athena polling plus a 60 s Bedrock call (insights/CLAUDE.md,
     * decided in #12). Billing is by actual duration.
     */
    static final Duration INSIGHTS_TIMEOUT = Duration.minutes(3);
    /**
     * Claude Haiku 4.5 through the EU cross-region inference profile (unverified: the id and that it is offered in
     * the deploy region; check the Bedrock console before the first demo run). Override with {@code -c
     * bedrockModelId=<id>}.
     */
    static final String DEFAULT_BEDROCK_MODEL_ID = "eu.anthropic.claude-haiku-4-5-20251001-v1:0";
    /**
     * Geographic prefixes of Bedrock cross-region inference profile ids (unverified: the list AWS documents may grow).
     * https://docs.aws.amazon.com/bedrock/latest/userguide/inference-profiles-support.html
     */
    static final Pattern INFERENCE_PROFILE_ID = Pattern.compile("^(us|eu|apac|jp|au|ca|us-gov|global)\\.(.+)$");

    /**
     * Name of the SSM SecureString with the AEMET API key (#35). Created by hand before the deploy (CloudFormation
     * cannot create a SecureString, infra/CLAUDE.md); override with {@code -c aemetApiKeyParameter=<name>}.
     */
    static final String DEFAULT_AEMET_API_KEY_PARAMETER = "/spain-energy-lakehouse/aemet-api-key";

    static final String ATHENA_WORKGROUP = "lakehouse";
    static final String ATHENA_RESULTS_PREFIX = "athena-results/";
    /** 1 GB per query (the minimum Athena accepts is 10 MB); one gold day is a few KB. Athena bills 5 USD per TB. */
    static final long ATHENA_BYTES_SCANNED_CUTOFF = 1_000_000_000L;
    /** Query results are only read right after the query, by the same caller. */
    static final Duration ATHENA_RESULTS_EXPIRATION = Duration.days(7);

    /** The jars deployed by the stack, all built by {@code mvn -B package}. */
    public record Jars(Path ingestion, Path sparkJobs, Path insights) {
        public Jars {
            Objects.requireNonNull(ingestion, "ingestion");
            Objects.requireNonNull(sparkJobs, "sparkJobs");
            Objects.requireNonNull(insights, "insights");
        }
    }

    private final Bucket bucket;
    private final Function ingestion;
    private final Function insights;
    private final CfnWorkGroup athenaWorkGroup;
    private final List<CfnNamedQuery> athenaQueries;
    private final Role sparkJobRole;
    private final SparkJobs sparkJobs;
    private final Queue failures;
    private final Topic alerts;
    private final DailyPipeline pipeline;

    public LakehouseStack(
            Construct scope,
            String id,
            StackProps props,
            String alertEmail,
            Jars jars,
            String bedrockModelId,
            String aemetApiKeyParameter,
            boolean emr) {
        super(scope, id, props);
        Objects.requireNonNull(jars, "jars");
        Objects.requireNonNull(bedrockModelId, "bedrockModelId");
        Objects.requireNonNull(aemetApiKeyParameter, "aemetApiKeyParameter");

        // Retained on stack deletion: losing bronze would lose history the API may not serve again.
        bucket = Bucket.Builder.create(this, "LakeBucket")
                .blockPublicAccess(BlockPublicAccess.BLOCK_ALL)
                .enforceSsl(true)
                .encryption(BucketEncryption.S3_MANAGED)
                .removalPolicy(RemovalPolicy.RETAIN)
                // Parts of a failed multipart upload are billed but invisible in listings (decided in #5).
                // https://docs.aws.amazon.com/AmazonS3/latest/userguide/mpu-abort-incomplete-mpu-lifecycle-config.html
                .lifecycleRules(List.of(
                        LifecycleRule.builder()
                                .id("abort-incomplete-multipart-uploads")
                                .abortIncompleteMultipartUploadAfter(Duration.days(1))
                                .build(),
                        // Athena writes a result file per query; nothing reads them after the query (#26).
                        LifecycleRule.builder()
                                .id("expire-athena-results")
                                .prefix(ATHENA_RESULTS_PREFIX)
                                .expiration(ATHENA_RESULTS_EXPIRATION)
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
                .description("Pulls one day of REE demand or AEMET weather into the bronze prefix")
                .runtime(Runtime.JAVA_21)
                .architecture(Architecture.ARM_64)
                .handler(INGESTION_HANDLER)
                .code(Code.fromAsset(jars.ingestion().toString()))
                .memorySize(512)
                .timeout(INGESTION_TIMEOUT)
                // The AEMET key is read from SSM at run time, never stored in the environment or the template.
                .environment(
                        Map.of("BUCKET_NAME", bucket.getBucketName(), "AEMET_API_KEY_PARAMETER", aemetApiKeyParameter))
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
        // GetParameter only (the handler reads one parameter with decryption). No kms:Decrypt: the SecureString uses
        // the AWS managed key aws/ssm, which "has Decrypt permission for all IAM principals within the AWS account".
        // A customer managed key would need kms:Decrypt on that key.
        // https://docs.aws.amazon.com/systems-manager/latest/userguide/sysman-paramstore-access.html
        ingestion.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("ReadAemetApiKey")
                .actions(List.of("ssm:GetParameter"))
                .resources(List.of(ssmParameterArn(aemetApiKeyParameter)))
                .build());

        athenaWorkGroup = createAthenaWorkGroup();
        // Example queries over gold (#13), saved in the workgroup: one per .sql file in the athena/ resources.
        athenaQueries = AthenaQueries.create(this, athenaWorkGroup, AthenaQueries.load());
        insights = createInsightsFunction(jars.insights(), bedrockModelId);

        sparkJobRole = createSparkJobRole();
        // No EMR Serverless application with `-c emr=false`: its vCPU quota can be 0 (ADR-006, decided in #33).
        sparkJobs = emr ? new SparkJobs(this, "SparkJobs", jars.sparkJobs(), sparkJobRole) : null;
        pipeline = new DailyPipeline(this, "DailyPipeline", ingestion, insights, failures, sparkJobs, bucket);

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
     * The workgroup the insights Lambda (and #13's queries) run in. Its settings are enforced, so a client cannot send
     * results elsewhere or lift the per-query scan cutoff. Results go to the lake bucket under {@link
     * #ATHENA_RESULTS_PREFIX}, expired by a lifecycle rule.
     * https://docs.aws.amazon.com/athena/latest/ug/workgroups-settings-override.html
     */
    private CfnWorkGroup createAthenaWorkGroup() {
        return CfnWorkGroup.Builder.create(this, "AthenaWorkGroup")
                .name(ATHENA_WORKGROUP)
                .description("Queries on the lake (insights Lambda, example queries)")
                .state("ENABLED")
                // Deleting the stack deletes the workgroup with its query history (no data is stored in it).
                .recursiveDeleteOption(true)
                .workGroupConfiguration(CfnWorkGroup.WorkGroupConfigurationProperty.builder()
                        .enforceWorkGroupConfiguration(true)
                        .bytesScannedCutoffPerQuery(ATHENA_BYTES_SCANNED_CUTOFF)
                        .publishCloudWatchMetricsEnabled(false)
                        .resultConfiguration(CfnWorkGroup.ResultConfigurationProperty.builder()
                                .outputLocation(bucket.s3UrlForObject(ATHENA_RESULTS_PREFIX))
                                .encryptionConfiguration(CfnWorkGroup.EncryptionConfigurationProperty.builder()
                                        .encryptionOption("SSE_S3")
                                        .build())
                                .build())
                        .build())
                .build();
    }

    /**
     * The insights Lambda (#12): reads one day of gold through Athena, asks Bedrock for the summary and writes it to
     * {@code insights/daily_summary/}. Invoked by the pipeline after {@code SilverToGold}. No VPC, 7-day logs.
     */
    private Function createInsightsFunction(Path jar, String bedrockModelId) {
        LogGroup logs = LogGroup.Builder.create(this, "InsightsLogs")
                .retention(RetentionDays.ONE_WEEK)
                .removalPolicy(RemovalPolicy.DESTROY)
                .build();
        Function function = Function.Builder.create(this, "InsightsFunction")
                .description("Writes the daily LLM summary of one Spanish day of gold demand")
                .runtime(Runtime.JAVA_21)
                .architecture(Architecture.ARM_64)
                .handler(INSIGHTS_HANDLER)
                .code(Code.fromAsset(jar.toString()))
                .memorySize(512)
                .timeout(INSIGHTS_TIMEOUT)
                // No ATHENA_OUTPUT_LOCATION: the workgroup enforces its own results location.
                .environment(Map.of(
                        "BUCKET_NAME", bucket.getBucketName(),
                        "ATHENA_WORKGROUP", ATHENA_WORKGROUP,
                        "BEDROCK_MODEL_ID", bedrockModelId))
                .logGroup(logs)
                // Like ingestion: the state machine owns retries and alerts.
                .retryAttempts(0)
                .build();

        String regionAccount = ":" + getRegion() + ":" + getAccount() + ":";
        // Athena checks the caller's Glue and S3 permissions for the tables it reads and the results it writes.
        // https://docs.aws.amazon.com/athena/latest/ug/workgroups-iam-policy.html
        // https://docs.aws.amazon.com/athena/latest/ug/fine-grained-access-to-glue-resources.html
        function.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("RunAthenaQueries")
                .actions(List.of(
                        "athena:StartQueryExecution",
                        "athena:GetQueryExecution",
                        "athena:GetQueryResults",
                        "athena:StopQueryExecution"))
                .resources(
                        List.of("arn:" + getPartition() + ":athena" + regionAccount + "workgroup/" + ATHENA_WORKGROUP))
                .build());
        String catalog = "arn:" + getPartition() + ":glue" + regionAccount;
        function.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("ReadGoldCatalog")
                .actions(List.of("glue:GetDatabase", "glue:GetTable"))
                .resources(List.of(catalog + "catalog", catalog + "database/gold", catalog + "table/gold/*"))
                .build());
        function.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("ReadGold")
                .actions(List.of("s3:GetObject"))
                .resources(List.of(bucket.arnForObjects("gold/*")))
                .build());
        function.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("AthenaResults")
                .actions(List.of("s3:GetObject", "s3:PutObject", "s3:AbortMultipartUpload"))
                .resources(List.of(bucket.arnForObjects(ATHENA_RESULTS_PREFIX + "*")))
                .build());
        function.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("ListGoldAndResults")
                .actions(List.of("s3:ListBucket"))
                .resources(List.of(bucket.getBucketArn()))
                .conditions(Map.of("StringLike", Map.of("s3:prefix", List.of("gold/*", ATHENA_RESULTS_PREFIX + "*"))))
                .build());
        function.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("LocateResultsBucket")
                .actions(List.of("s3:GetBucketLocation"))
                .resources(List.of(bucket.getBucketArn()))
                .build());
        function.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("WriteSummary")
                .actions(List.of("s3:PutObject"))
                .resources(List.of(bucket.arnForObjects("insights/daily_summary/*")))
                .build());
        function.addToRolePolicy(PolicyStatement.Builder.create()
                .sid("InvokeSummaryModel")
                .actions(List.of("bedrock:InvokeModel"))
                .resources(bedrockResources(bedrockModelId))
                .build());
        return function;
    }

    /**
     * What {@code bedrock:InvokeModel} needs for {@code modelId}. A cross-region inference profile needs the profile
     * in this region and the foundation model in every region it routes to (hence {@code *}); a plain model id needs
     * only the foundation model here.
     * https://docs.aws.amazon.com/bedrock/latest/userguide/inference-profiles-prereq.html
     */
    List<String> bedrockResources(String modelId) {
        String bedrock = "arn:" + getPartition() + ":bedrock:";
        Matcher profile = INFERENCE_PROFILE_ID.matcher(modelId);
        if (profile.matches()) {
            return List.of(
                    bedrock + getRegion() + ":" + getAccount() + ":inference-profile/" + modelId,
                    bedrock + "*::foundation-model/" + profile.group(2));
        }
        return List.of(bedrock + getRegion() + "::foundation-model/" + modelId);
    }

    /**
     * ARN of the parameter {@code name}: {@code arn:<partition>:ssm:<region>:<account>:parameter/<name>}, with the
     * leading slash of a hierarchical name dropped, so {@code /a/b} gives {@code parameter/a/b}, as in the
     * Parameter Store IAM examples.
     * https://docs.aws.amazon.com/systems-manager/latest/userguide/sysman-paramstore-access.html
     */
    String ssmParameterArn(String name) {
        String path = name.startsWith("/") ? name.substring(1) : name;
        return "arn:" + getPartition() + ":ssm:" + getRegion() + ":" + getAccount() + ":parameter/" + path;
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

    public Function insights() {
        return insights;
    }

    public CfnWorkGroup athenaWorkGroup() {
        return athenaWorkGroup;
    }

    public List<CfnNamedQuery> athenaQueries() {
        return athenaQueries;
    }

    public Role sparkJobRole() {
        return sparkJobRole;
    }

    /** The Spark jobs, or {@code null} when the stack was built with {@code -c emr=false}. */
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
