package dev.spainenergy.infra;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.services.emrserverless.CfnApplication;
import software.amazon.awscdk.services.iam.IRole;
import software.amazon.awscdk.services.iam.PolicyStatement;
import software.amazon.awscdk.services.s3.assets.Asset;
import software.constructs.Construct;

/**
 * The EMR Serverless application that runs the Spark jobs, and the shaded {@code spark-jobs} jar as a CDK asset.
 * Cost rules (CLAUDE.md, EMR Serverless only for demo runs): starts on job submission, stops after {@value
 * #IDLE_TIMEOUT_MINUTES} idle minutes (the default is 15), capped at {@value #MAX_CPU} / {@value #MAX_MEMORY}, ARM
 * (Graviton). No network configuration: no VPC, so no NAT Gateway; the jobs only talk to S3 and Glue in the region
 * (unverified: the docs do not say what a job without a VPC can reach; the first demo run checks it).
 * https://docs.aws.amazon.com/emr/latest/EMR-Serverless-UserGuide/app-behavior.html
 */
public final class SparkJobs extends Construct {

    /**
     * EMR's Spark 3.5.8 per the release page (unverified until the first run); {@code spark-jobs} compiles against
     * 3.5.10, a later patch of the same 3.5 line (ADR-001).
     */
    static final String RELEASE_LABEL = "emr-7.14.0";

    static final int IDLE_TIMEOUT_MINUTES = 1;
    /** Room for the driver and one executor of each job (1 vCPU, 4 GB each), with headroom. */
    static final String MAX_CPU = "4 vCPU";

    static final String MAX_MEMORY = "16 GB";
    static final String MAX_DISK = "100 GB";

    private final CfnApplication application;
    private final Asset jar;
    private final IRole jobRole;

    public SparkJobs(Construct scope, String id, Path sparkJobsJar, IRole jobRole) {
        super(scope, id);
        Objects.requireNonNull(sparkJobsJar, "sparkJobsJar");
        this.jobRole = Objects.requireNonNull(jobRole, "jobRole");

        application = CfnApplication.Builder.create(this, "Application")
                .name("spain-energy-lakehouse")
                .type("SPARK")
                .releaseLabel(RELEASE_LABEL)
                .architecture("ARM64")
                .autoStartConfiguration(CfnApplication.AutoStartConfigurationProperty.builder()
                        .enabled(true)
                        .build())
                .autoStopConfiguration(CfnApplication.AutoStopConfigurationProperty.builder()
                        .enabled(true)
                        .idleTimeoutMinutes(IDLE_TIMEOUT_MINUTES)
                        .build())
                .maximumCapacity(CfnApplication.MaximumAllowedResourcesProperty.builder()
                        .cpu(MAX_CPU)
                        .memory(MAX_MEMORY)
                        .disk(MAX_DISK)
                        .build())
                .build();

        // Uploaded to the CDK bootstrap staging bucket on deploy; no BucketDeployment (it would add a Lambda).
        jar = Asset.Builder.create(this, "Jar").path(sparkJobsJar.toString()).build();
        // Explicit statement instead of jar.grantRead(): that helper adds List and KMS actions (infra/CLAUDE.md).
        jobRole.addToPrincipalPolicy(PolicyStatement.Builder.create()
                .sid("ReadSparkJobsJar")
                .actions(List.of("s3:GetObject"))
                .resources(List.of("arn:" + Stack.of(this).getPartition() + ":s3:::" + jar.getS3BucketName() + "/"
                        + jar.getS3ObjectKey()))
                .build());
    }

    public String applicationId() {
        return application.getAttrApplicationId();
    }

    public String applicationArn() {
        return application.getAttrArn();
    }

    /** The role the job runs assume ({@code SparkJobRole}). */
    public IRole jobRole() {
        return jobRole;
    }

    public Asset jar() {
        return jar;
    }
}
