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
 * the project version).
 * Account and region come from the CLI profile ({@code CDK_DEFAULT_ACCOUNT}, {@code CDK_DEFAULT_REGION}); nothing
 * account-specific is committed.
 */
public final class LakehouseApp {

    static final String ALERT_EMAIL = "alertEmail";
    static final String INGESTION_JAR = "ingestionJar";
    /** Set by exec-maven-plugin (infra/pom.xml) to {@code ${project.version}}, so no version is repeated here. */
    static final String VERSION_PROPERTY = "lakehouse.version";

    /** The two stacks of the app; {@code lakehouse} depends on {@code budget}. */
    public record Stacks(BudgetStack budget, LakehouseStack lakehouse) {}

    private LakehouseApp() {}

    public static void main(String[] args) {
        App app = new App();
        Object jar = app.getNode().tryGetContext(INGESTION_JAR);
        build(app, ingestionJar(jar == null ? null : jar.toString(), System.getProperty(VERSION_PROPERTY)));
        app.synth();
    }

    /**
     * The ingestion jar: the {@code ingestionJar} context if given, else the jar {@code mvn package} builds for the
     * project version (decided in #5).
     *
     * @throws IllegalArgumentException if neither is available (the app was not started through Maven)
     */
    static Path ingestionJar(String contextValue, String projectVersion) {
        if (contextValue != null && !contextValue.isBlank()) {
            return Path.of(contextValue.strip());
        }
        if (projectVersion == null || projectVersion.isBlank()) {
            throw new IllegalArgumentException("System property '" + VERSION_PROPERTY + "' is not set: run the app"
                    + " through `cdk` (mvn exec:java) or pass -c " + INGESTION_JAR + "=<path to the jar>");
        }
        return Path.of("..", "ingestion", "target", "ingestion-" + projectVersion.strip() + ".jar");
    }

    /**
     * Adds both stacks to {@code app}. The lakehouse stack depends on the budget stack, so {@code cdk deploy --all}
     * creates the 1 USD alert before any other resource.
     *
     * @throws IllegalArgumentException if the {@code alertEmail} context is missing or blank, or the jar is missing
     */
    public static Stacks build(App app, Path ingestionJar) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(ingestionJar, "ingestionJar");
        String email = alertEmail(app);
        if (!Files.isRegularFile(ingestionJar)) {
            throw new IllegalArgumentException(
                    "Ingestion jar not found at " + ingestionJar + ": run `mvn -B package` first");
        }
        StackProps props = StackProps.builder().env(targetEnvironment()).build();
        // The budget has no assets, so it deploys with the CLI credentials and needs no `cdk bootstrap`:
        // it can exist before any other deploy, the CDKToolkit bootstrap stack included.
        // https://docs.aws.amazon.com/cdk/api/v2/docs/aws-cdk-lib.CliCredentialsStackSynthesizer.html
        StackProps budgetProps = StackProps.builder()
                .env(targetEnvironment())
                .synthesizer(new CliCredentialsStackSynthesizer())
                .build();
        BudgetStack budget = new BudgetStack(app, "LakehouseBudget", budgetProps, email);
        LakehouseStack lakehouse = new LakehouseStack(app, "Lakehouse", props, email, ingestionJar);
        lakehouse.addStackDependency(budget);
        return new Stacks(budget, lakehouse);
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
