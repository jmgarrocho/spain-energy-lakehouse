package dev.spainenergy.infra;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import software.amazon.awscdk.App;
import software.amazon.awscdk.Environment;
import software.amazon.awscdk.StackProps;

/**
 * CDK entry point. Required context: {@code alertEmail} (e.g. {@code cdk deploy --all -c alertEmail=<your email>}).
 * Optional context: {@code ingestionJar}, the shaded ingestion jar (default: the one {@code mvn package} builds for
 * the project version); {@code sparkJobsJar}, the shaded Spark jobs jar (default: the {@code -all} jar of {@code
 * spark-jobs}); {@code insightsJar}, the shaded insights jar; {@code bedrockModelId}, the Bedrock model or inference
 * profile id of the daily summary (default {@link LakehouseStack#DEFAULT_BEDROCK_MODEL_ID}); {@code emr}, {@code false}
 * to deploy without the EMR Serverless application (default {@code true}).
 * Account and region come from the CLI profile ({@code CDK_DEFAULT_ACCOUNT}, {@code CDK_DEFAULT_REGION}); nothing
 * account-specific is committed.
 */
public final class LakehouseApp {

    static final String ALERT_EMAIL = "alertEmail";
    static final String INGESTION_JAR = "ingestionJar";
    static final String SPARK_JOBS_JAR = "sparkJobsJar";
    static final String INSIGHTS_JAR = "insightsJar";
    static final String BEDROCK_MODEL_ID = "bedrockModelId";
    static final String EMR = "emr";
    /** Set by exec-maven-plugin (infra/pom.xml) to {@code ${project.version}}, so no version is repeated here. */
    static final String VERSION_PROPERTY = "lakehouse.version";

    /** The two stacks of the app; {@code lakehouse} depends on {@code budget}. */
    public record Stacks(BudgetStack budget, LakehouseStack lakehouse) {}

    private LakehouseApp() {}

    public static void main(String[] args) {
        App app = new App();
        String version = System.getProperty(VERSION_PROPERTY);
        build(
                app,
                ingestionJar(context(app, INGESTION_JAR), version),
                sparkJobsJar(context(app, SPARK_JOBS_JAR), version),
                insightsJar(context(app, INSIGHTS_JAR), version));
        app.synth();
    }

    /**
     * The ingestion jar: the {@code ingestionJar} context if given, else the jar {@code mvn package} builds for the
     * project version (decided in #5).
     *
     * @throws IllegalArgumentException if neither is available (the app was not started through Maven)
     */
    static Path ingestionJar(String contextValue, String projectVersion) {
        return jar(contextValue, projectVersion, INGESTION_JAR, "ingestion", "");
    }

    /**
     * The Spark jobs jar: the {@code sparkJobsJar} context if given, else the shaded {@code -all} jar {@code mvn
     * package} builds in {@code spark-jobs} for the project version.
     *
     * @throws IllegalArgumentException if neither is available (the app was not started through Maven)
     */
    static Path sparkJobsJar(String contextValue, String projectVersion) {
        return jar(contextValue, projectVersion, SPARK_JOBS_JAR, "spark-jobs", "-all");
    }

    /**
     * The insights jar: the {@code insightsJar} context if given, else the shaded jar {@code mvn package} builds in
     * {@code insights} for the project version.
     *
     * @throws IllegalArgumentException if neither is available (the app was not started through Maven)
     */
    static Path insightsJar(String contextValue, String projectVersion) {
        return jar(contextValue, projectVersion, INSIGHTS_JAR, "insights", "");
    }

    private static Path jar(
            String contextValue, String projectVersion, String contextKey, String module, String classifier) {
        if (contextValue != null && !contextValue.isBlank()) {
            return Path.of(contextValue.strip());
        }
        if (projectVersion == null || projectVersion.isBlank()) {
            throw new IllegalArgumentException("System property '" + VERSION_PROPERTY + "' is not set: run the app"
                    + " through `cdk` (mvn exec:java) or pass -c " + contextKey + "=<path to the jar>");
        }
        return Path.of("..", module, "target", module + "-" + projectVersion.strip() + classifier + ".jar");
    }

    private static String context(App app, String key) {
        Object value = app.getNode().tryGetContext(key);
        return value == null ? null : value.toString();
    }

    /**
     * Adds both stacks to {@code app}. The lakehouse stack depends on the budget stack, so {@code cdk deploy --all}
     * creates the 1 USD alert before any other resource.
     *
     * @throws IllegalArgumentException if the {@code alertEmail} context is missing or blank, or a jar is missing
     */
    public static Stacks build(App app, Path ingestionJar, Path sparkJobsJar, Path insightsJar) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(ingestionJar, "ingestionJar");
        Objects.requireNonNull(sparkJobsJar, "sparkJobsJar");
        Objects.requireNonNull(insightsJar, "insightsJar");
        String email = alertEmail(app);
        requireJar("Ingestion", ingestionJar);
        requireJar("Spark jobs", sparkJobsJar);
        requireJar("Insights", insightsJar);
        String modelId = bedrockModelId(app);
        StackProps props = StackProps.builder().env(targetEnvironment()).build();
        // The budget is a custom resource with a Lambda asset, so it needs `cdk bootstrap` like the lakehouse
        // stack: the order is bootstrap, budget, lakehouse (ADR-005, decided in #33).
        BudgetStack budget = new BudgetStack(app, "LakehouseBudget", props, email);
        LakehouseStack lakehouse = new LakehouseStack(
                app,
                "Lakehouse",
                props,
                email,
                new LakehouseStack.Jars(ingestionJar, sparkJobsJar, insightsJar),
                modelId,
                emr(app));
        lakehouse.addStackDependency(budget);
        return new Stacks(budget, lakehouse);
    }

    private static void requireJar(String name, Path jar) {
        if (!Files.isRegularFile(jar)) {
            throw new IllegalArgumentException(name + " jar not found at " + jar + ": run `mvn -B package` first");
        }
    }

    /**
     * The {@code bedrockModelId} context, or {@link LakehouseStack#DEFAULT_BEDROCK_MODEL_ID} when absent or blank.
     * Only a model id or a system inference profile id is accepted: an ARN would give a malformed IAM resource that
     * only fails (AccessDenied) on the paid demo run, after the Spark jobs (decided in #26).
     *
     * @throws IllegalArgumentException if the value is an ARN or contains {@code /}
     */
    private static String bedrockModelId(App app) {
        String value = context(app, BEDROCK_MODEL_ID);
        if (value == null || value.isBlank()) {
            return LakehouseStack.DEFAULT_BEDROCK_MODEL_ID;
        }
        String id = value.strip();
        if (id.startsWith("arn:") || id.contains("/")) {
            throw new IllegalArgumentException("Context value '" + BEDROCK_MODEL_ID + "' must be a Bedrock model id or"
                    + " system inference profile id (e.g. " + LakehouseStack.DEFAULT_BEDROCK_MODEL_ID
                    + "), not an ARN: "
                    + id);
        }
        return id;
    }

    /**
     * The {@code emr} context: {@code true} (default) deploys the EMR Serverless application; {@code false} leaves it
     * out, for an account whose EMR Serverless vCPU quota is 0 (ADR-006, decided in #33).
     *
     * @throws IllegalArgumentException if the value is neither {@code true} nor {@code false}
     */
    static boolean emr(App app) {
        String value = context(app, EMR);
        if (value == null || value.isBlank()) {
            return true;
        }
        return switch (value.strip()) {
            case "true" -> true;
            case "false" -> false;
            default ->
                throw new IllegalArgumentException(
                        "Context value '" + EMR + "' must be true or false: " + value.strip());
        };
    }

    private static String alertEmail(App app) {
        Object value = app.getNode().tryGetContext(ALERT_EMAIL);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalArgumentException("Context value '" + ALERT_EMAIL
                    + "' is required for the budget and failure alerts: pass -c " + ALERT_EMAIL + "=<email>");
        }
        return value.toString().strip();
    }

    /** Environment-agnostic when the CLI gives no account or region (unit tests). */
    private static Environment targetEnvironment() {
        return Environment.builder()
                .account(System.getenv("CDK_DEFAULT_ACCOUNT"))
                .region(System.getenv("CDK_DEFAULT_REGION"))
                .build();
    }
}
