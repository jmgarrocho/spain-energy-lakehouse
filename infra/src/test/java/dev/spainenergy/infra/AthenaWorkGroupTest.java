package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.render;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #26, criterion 6 (workgroup and results): the stack's Athena workgroup enforces the results location
 * {@code s3://<bucket>/athena-results/} with a per-query scanned-bytes cutoff, and the bucket expires
 * {@code athena-results/} objects after 7 days. The missing-jar part is in {@link InsightsJarPathTest}.
 */
class AthenaWorkGroupTest {

    /** Athena's minimum for BytesScannedCutoffPerQuery is 10 MB (AWS::Athena::WorkGroup docs). */
    private static final long MIN_CUTOFF = 10_000_000L;

    /** 1 GB per query (infra/CLAUDE.md, #26): at 5 USD/TB, a runaway query costs half a cent at most. */
    private static final long MAX_CUTOFF = 1_073_741_824L;

    @TempDir
    static Path tempDir;

    private static LakehouseStack stack;
    private static Template template;
    private static Map<String, Object> workGroup;
    private static String bucketId;

    @BeforeAll
    static void synth() throws IOException {
        stack = InfraFixtures.synth(tempDir).lakehouse();
        template = Template.fromStack(stack);
        workGroup = props(template.findResources("AWS::Athena::WorkGroup")
                .get(onlyLogicalId(template, "AWS::Athena::WorkGroup")));
        bucketId = onlyLogicalId(template, "AWS::S3::Bucket");
    }

    private static Map<?, ?> configuration() {
        Map<?, ?> config = (Map<?, ?>) workGroup.get("WorkGroupConfiguration");
        assertNotNull(config, "the workgroup needs a WorkGroupConfiguration");
        return config;
    }

    private static List<Map<?, ?>> lifecycleRules() {
        Map<String, Object> bucket =
                props(template.findResources("AWS::S3::Bucket").get(bucketId));
        Map<?, ?> lifecycle = (Map<?, ?>) bucket.get("LifecycleConfiguration");
        assertNotNull(lifecycle, "the bucket needs lifecycle rules");
        return InfraFixtures.asList(lifecycle.get("Rules")).stream()
                .<Map<?, ?>>map(r -> (Map<?, ?>) r)
                .toList();
    }

    private static String prefixOf(Map<?, ?> rule) {
        if (rule.get("Prefix") != null) {
            return String.valueOf(rule.get("Prefix"));
        }
        if (rule.get("Filter") instanceof Map<?, ?> filter && filter.get("Prefix") != null) {
            return String.valueOf(filter.get("Prefix"));
        }
        return "";
    }

    @Test
    void stackHasOneAthenaWorkgroupNamedLakehouse() {
        assertEquals("lakehouse", workGroup.get("Name"));
        assertEquals(LakehouseStack.ATHENA_WORKGROUP, workGroup.get("Name"));
        assertEquals("lakehouse", stack.athenaWorkGroup().getName(), "the stack exposes its workgroup");
    }

    @Test
    void workgroupEnforcesItsSettings() {
        assertEquals(Boolean.TRUE, configuration().get("EnforceWorkGroupConfiguration"), "settings must be enforced");
    }

    @Test
    void workgroupWritesResultsUnderAthenaResultsInTheLakeBucket() {
        Map<?, ?> result = (Map<?, ?>) configuration().get("ResultConfiguration");
        assertNotNull(result, "the workgroup needs a ResultConfiguration");

        assertEquals("s3://${" + bucketId + "}/athena-results/", render(result.get("OutputLocation")));
        assertEquals("athena-results/", LakehouseStack.ATHENA_RESULTS_PREFIX);
    }

    @Test
    void workgroupHasAPerQueryScannedBytesCutoff() {
        Object cutoff = configuration().get("BytesScannedCutoffPerQuery");

        assertTrue(cutoff instanceof Number, "BytesScannedCutoffPerQuery must be set: " + configuration());
        long bytes = ((Number) cutoff).longValue();
        assertTrue(bytes >= MIN_CUTOFF, "below Athena's 10 MB minimum: " + bytes);
        assertTrue(bytes <= MAX_CUTOFF, "the cutoff must cap a runaway query at 1 GB: " + bytes);
    }

    @Test
    void bucketExpiresAthenaResultsAfter7Days() {
        boolean found = lifecycleRules().stream()
                .anyMatch(r -> "athena-results/".equals(prefixOf(r))
                        && "Enabled".equals(r.get("Status"))
                        && r.get("ExpirationInDays") instanceof Number n
                        && n.intValue() == 7);

        assertTrue(found, "an enabled rule must expire athena-results/ after 7 days: " + lifecycleRules());
    }

    @Test
    void onlyAthenaResultsExpireNeverTheLakeLayersOrSummaries() {
        // An expiration without the prefix would delete bronze/silver/gold and the daily summaries after 7 days.
        for (Map<?, ?> rule : lifecycleRules()) {
            if (rule.containsKey("ExpirationInDays") || rule.containsKey("ExpirationDate")) {
                assertEquals("athena-results/", prefixOf(rule), "only athena-results/ may expire: " + rule);
            }
        }
    }

    @Test
    void athenaResultsStayInTheSingleLakeBucket() {
        template.resourceCountIs("AWS::S3::Bucket", 1);
    }
}
