package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.render;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Match;
import software.amazon.awscdk.assertions.Template;

/** Criterion 1: storage and catalog. */
class StorageAndCatalogTest {

    @TempDir
    static Path tempDir;

    private static Template template;

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
    }

    @Test
    void hasExactlyOneBucket() {
        template.resourceCountIs("AWS::S3::Bucket", 1);
    }

    @Test
    void bucketBlocksAllPublicAccess() {
        template.hasResourceProperties(
                "AWS::S3::Bucket",
                Match.objectLike(Map.of(
                        "PublicAccessBlockConfiguration",
                        Map.of(
                                "BlockPublicAcls", true,
                                "BlockPublicPolicy", true,
                                "IgnorePublicAcls", true,
                                "RestrictPublicBuckets", true))));
    }

    @Test
    void bucketUsesS3ManagedEncryption() {
        template.hasResourceProperties(
                "AWS::S3::Bucket",
                Match.objectLike(Map.of(
                        "BucketEncryption",
                        Map.of(
                                "ServerSideEncryptionConfiguration",
                                Match.arrayWith(List.of(Match.objectLike(Map.of(
                                        "ServerSideEncryptionByDefault", Map.of("SSEAlgorithm", "AES256")))))))));
    }

    @Test
    void bucketAbortsIncompleteMultipartUploadsAfterOneDay() {
        template.hasResourceProperties(
                "AWS::S3::Bucket",
                Match.objectLike(Map.of(
                        "LifecycleConfiguration",
                        Map.of(
                                "Rules",
                                Match.arrayWith(List.of(Match.objectLike(Map.of(
                                        "Status",
                                        "Enabled",
                                        "AbortIncompleteMultipartUpload",
                                        Map.of("DaysAfterInitiation", 1)))))))));
    }

    @Test
    void bucketAndGlueDatabasesAreRetainedOnStackDeletion() {
        template.hasResource("AWS::S3::Bucket", Match.objectLike(Map.of("DeletionPolicy", "Retain")));
        Map<String, Map<String, Object>> databases = template.findResources("AWS::Glue::Database");
        assertEquals(2, databases.size());
        databases.forEach((id, db) -> assertEquals("Retain", db.get("DeletionPolicy"), id + " must be retained"));
    }

    @Test
    void bucketEnforcesSsl() {
        String bucketId = onlyLogicalId(template, "AWS::S3::Bucket");
        template.hasResourceProperties(
                "AWS::S3::BucketPolicy",
                Match.objectLike(Map.of(
                        "Bucket", Map.of("Ref", bucketId),
                        "PolicyDocument",
                                Match.objectLike(Map.of(
                                        "Statement",
                                        Match.arrayWith(List.of(Match.objectLike(Map.of(
                                                "Effect",
                                                "Deny",
                                                "Condition",
                                                Map.of("Bool", Map.of("aws:SecureTransport", "false")))))))))));
    }

    @Test
    void hasSilverAndGoldGlueDatabasesUnderTheBucket() {
        String bucketId = onlyLogicalId(template, "AWS::S3::Bucket");

        Map<String, String> locationByName = new TreeMap<>();
        template.findResources("AWS::Glue::Database").values().forEach(db -> {
            Map<?, ?> input = (Map<?, ?>) props(db).get("DatabaseInput");
            locationByName.put(String.valueOf(input.get("Name")), render(input.get("LocationUri")));
        });

        assertEquals(
                List.of("gold", "silver"),
                List.copyOf(locationByName.keySet()),
                "Glue databases must be named exactly silver and gold");
        for (Map.Entry<String, String> db : locationByName.entrySet()) {
            String expectedPrefix = "s3://${" + bucketId + "}/" + db.getKey();
            assertTrue(
                    db.getValue().startsWith(expectedPrefix),
                    db.getKey() + " location " + db.getValue() + " must start with " + expectedPrefix);
        }
    }
}
