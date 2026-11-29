package dev.spainenergy.infra;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import software.amazon.awscdk.App;
import software.amazon.awscdk.CliCredentialsStackSynthesizer;
import software.amazon.awscdk.Environment;
import software.amazon.awscdk.StackProps;

/**
 * CDK entry point. Required context: {@code alertEmail} (e.g. {@code cdk deploy --all -c alertEmail=<your email>}).
 * Optional context: {@code ingestionJar}, the shaded ingestion jar (default: the one {@code mvn package} builds for
 * the project version); {@code sparkJobsJar}, the shaded Spark jobs jar (default: the {@code -all} jar of {@code
 * spark-jobs}).
 * Account and region come from the CLI profile ({@code CDK_DEFAULT_ACCOUNT}, {@code CDK_DEFAULT_REGION}); nothing
 * account-specific is committed.
 */
public final class LakehouseApp {

    static final String ALERT_EMAIL = "alertEmail";
    static final String INGESTION_JAR = "ingestionJar";
    static final String SPARK_JOBS_JAR = "sparkJobsJar";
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
                sparkJobsJar(context(app, SPARK_JOBS_JAR), version));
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
    public static Stacks build(App app, Path ingestionJar, Path sparkJobsJar) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(ingestionJar, "ingestionJar");
        Objects.requireNonNull(sparkJobsJar, "sparkJobsJar");
        String email = alertEmail(app);
        requireJar("Ingestion", ingestionJar);
        requireJar("Spark jobs", sparkJobsJar);
        StackProps props = StackProps.builder().env(targetEnvironment()).build();
        // The budget has no assets, so it deploys with the CLI credentials and needs no `cdk bootstrap`:
        // it can exist before any other deploy, the CDKToolkit bootstrap stack included.
        // https://docs.aws.amazon.com/cdk/api/v2/docs/aws-cdk-lib.CliCredentialsStackSynthesizer.html
        StackProps budgetProps = StackProps.builder()
                .env(targetEnvironment())
                .synthesizer(new CliCredentialsStackSynthesizer())
                .build();
        BudgetStack budget = new BudgetStack(app, "LakehouseBudget", budgetProps, email);
        LakehouseStack lakehouse = new LakehouseStack(app, "Lakehouse", props, email, ingestionJar, sparkJobsJar);
        lakehouse.addStackDependency(budget);
        return new Stacks(budget, lakehouse);
    }

    private static void requireJar(String name, Path jar) {
        if (!Files.isRegularFile(jar)) {
            throw new IllegalArgumentException(name + " jar not found at " + jar + ": run `mvn -B package` first");
        }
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
