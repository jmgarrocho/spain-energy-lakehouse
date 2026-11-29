package dev.spainenergy.infra;

import static dev.spainenergy.infra.InfraFixtures.onlyLogicalId;
import static dev.spainenergy.infra.InfraFixtures.props;
import static dev.spainenergy.infra.InfraFixtures.render;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awscdk.assertions.Template;

/**
 * Story #13, criterion 1: one {@code AWS::Athena::NamedQuery} per {@code .sql} file under
 * {@code infra/src/main/resources/athena/}, in workgroup {@code lakehouse} and database {@code gold}, with the file's
 * content as {@code QueryString}, a name and a description. Criterion 6: the expected set comes from listing the
 * folder, so adding, renaming or removing a file needs no test change.
 */
class AthenaNamedQueriesTest {

    @TempDir
    static Path tempDir;

    private static Template template;
    private static Map<String, Map<String, Object>> namedQueries;
    /** NamedQuery properties by their {@code Name}. */
    private static final Map<String, Map<String, Object>> byName = new HashMap<>();

    @BeforeAll
    static void synth() throws IOException {
        template = Template.fromStack(InfraFixtures.synth(tempDir).lakehouse());
        namedQueries = template.findResources("AWS::Athena::NamedQuery");
        namedQueries.values().forEach(r -> byName.put(String.valueOf(props(r).get("Name")), props(r)));
    }

    private static Map<String, Object> query(String name) {
        Map<String, Object> q = byName.get(name);
        assertNotNull(q, "no NamedQuery named " + name + "; found " + byName.keySet());
        return q;
    }

    @Test
    void oneNamedQueryPerSqlFile() throws IOException {
        Set<String> files = AthenaQueriesTest.sqlFileNamesInFolder();

        assertEquals(files.size(), namedQueries.size(), "one NamedQuery per .sql file");
        assertEquals(files, new TreeSet<>(byName.keySet()), "NamedQuery names must be the file names without .sql");
    }

    @Test
    void exampleSetIsDeployedAsNamedQueries() {
        assertTrue(
                byName.keySet().containsAll(AthenaQueriesTest.EXPECTED_QUERIES),
                "expected " + AthenaQueriesTest.EXPECTED_QUERIES + " but found " + byName.keySet());
    }

    @Test
    void everyNamedQueryRunsInTheLakehouseWorkgroupAndIsCreatedAfterIt() {
        String workGroupId = onlyLogicalId(template, "AWS::Athena::WorkGroup");
        assertEquals(
                "lakehouse",
                props(template.findResources("AWS::Athena::WorkGroup").get(workGroupId))
                        .get("Name"));

        namedQueries.forEach((id, res) -> {
            String workGroup = render(props(res).get("WorkGroup"));
            // The Ref of AWS::Athena::WorkGroup is its name and orders the creation; a literal needs a DependsOn,
            // or CloudFormation may create the query before the workgroup exists.
            boolean ref = ("${" + workGroupId + "}").equals(workGroup);
            boolean literalWithDependsOn = "lakehouse".equals(workGroup)
                    && InfraFixtures.asList(res.get("DependsOn")).contains(workGroupId);
            assertTrue(ref || literalWithDependsOn, id + ": WorkGroup must be the lakehouse workgroup: " + workGroup);
        });
    }

    @Test
    void everyNamedQueryUsesTheGoldDatabase() {
        String goldDatabaseRef = goldGlueDatabaseRef();
        namedQueries.forEach((id, res) -> {
            String database = render(props(res).get("Database"));
            assertTrue(
                    "gold".equals(database) || database.equals(goldDatabaseRef),
                    id + ": Database must be gold: " + database);
        });
    }

    @Test
    void everyNamedQueryStringIsTheFileContent() throws IOException {
        for (String name : AthenaQueriesTest.sqlFileNamesInFolder()) {
            String content = Files.readString(AthenaQueriesTest.ATHENA_FOLDER.resolve(name + ".sql"));
            Object queryString = query(name).get("QueryString");

            assertTrue(queryString instanceof String, name + ": QueryString must be a plain string: " + queryString);
            assertEquals(content.strip(), ((String) queryString).strip(), name);
        }
    }

    @Test
    void everyNamedQueryHasTheFirstCommentLineAsDescription() {
        for (AthenaQueries.Query q : AthenaQueries.load()) {
            Object description = query(q.name()).get("Description");

            assertTrue(description instanceof String s && !s.isBlank(), q.name() + " needs a description");
            assertEquals(q.description(), description, q.name());
        }
    }

    @Test
    void namedQueryNamesAreUnique() {
        assertEquals(namedQueries.size(), byName.size(), "two NamedQuery resources share a Name: " + byName.keySet());
    }

    /** {@code ${<id>}} of the Glue database named {@code gold}, or null if none. */
    private static String goldGlueDatabaseRef() {
        for (Map.Entry<String, Map<String, Object>> e :
                template.findResources("AWS::Glue::Database").entrySet()) {
            Object input = props(e.getValue()).get("DatabaseInput");
            if (input instanceof Map<?, ?> m && "gold".equals(m.get("Name"))) {
                return "${" + e.getKey() + "}";
            }
        }
        return null;
    }

    @Test
    void namedQueriesAreTheOnlyAthenaAdditions() {
        // #13 ships saved queries only: the view is created by running its DDL by hand, never as a Glue table here.
        for (Map<String, Object> table :
                template.findResources("AWS::Glue::Table").values()) {
            Object input = props(table).get("TableInput");
            assertFalse(
                    String.valueOf(input).contains("demand_hourly_wide"),
                    "the wide view must not be a CDK-managed Glue table: " + input);
        }
    }
}
