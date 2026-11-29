package dev.spainenergy.infra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Story #13, criterion 6 (the query set follows the resource folder) and the loader rules behind criterion 1:
 * name = file name without {@code .sql}, description = first {@code -- } comment line, sql = file content, sorted by
 * name; an empty or a non-{@code .sql} file fails.
 */
class AthenaQueriesTest {

    /** Surefire runs in {@code infra/}. */
    static final Path ATHENA_FOLDER = Path.of("src/main/resources/athena");

    /** The example set of #13 (criteria 2, 3 and 5). More files may be added; these must exist. */
    static final Set<String> EXPECTED_QUERIES = Set.of(
            "create_view_demand_hourly_wide",
            "daily_profile",
            "forecast_error_by_day",
            "weekday_vs_weekend",
            "lineage_bronze_to_gold",
            "files_per_partition",
            "timestamp_offset_check");

    /** Names of the {@code .sql} files in the source folder, listed by the test itself (not by the code under test). */
    static Set<String> sqlFileNamesInFolder() throws IOException {
        try (Stream<Path> files = Files.list(ATHENA_FOLDER)) {
            return files.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".sql"))
                    .map(n -> n.substring(0, n.length() - ".sql".length()))
                    .collect(java.util.stream.Collectors.toCollection(TreeSet::new));
        }
    }

    private static Set<String> names(List<AthenaQueries.Query> queries) {
        TreeSet<String> names = new TreeSet<>();
        queries.forEach(q -> names.add(q.name()));
        return names;
    }

    // ---------------------------------------------------------------- the real folder

    @Test
    void resourceFolderHoldsOnlySqlFiles() throws IOException {
        try (Stream<Path> files = Files.list(ATHENA_FOLDER)) {
            List<String> others = files.map(p -> p.getFileName().toString())
                    .filter(n -> !n.endsWith(".sql") && !n.startsWith("."))
                    .toList();
            assertTrue(others.isEmpty(), "only .sql files belong in " + ATHENA_FOLDER + ": " + others);
        }
    }

    @Test
    void exampleSetContainsEveryExpectedQuery() throws IOException {
        Set<String> names = sqlFileNamesInFolder();

        assertTrue(names.containsAll(EXPECTED_QUERIES), "missing queries: " + diff(EXPECTED_QUERIES, names));
    }

    @Test
    void loadFromClasspathReturnsOneQueryPerSqlFileInTheResourceFolder() throws IOException {
        // A file added, renamed or removed shows up here without a code change.
        assertEquals(sqlFileNamesInFolder(), names(AthenaQueries.load()));
    }

    @Test
    void loadFromClasspathMatchesLoadFromTheSourceFolder() throws IOException {
        assertEquals(AthenaQueries.load(ATHENA_FOLDER), AthenaQueries.load());
    }

    @Test
    void loadedQueriesAreSortedByName() {
        List<String> names =
                AthenaQueries.load().stream().map(AthenaQueries.Query::name).toList();

        assertEquals(names.stream().sorted().toList(), names);
    }

    @Test
    void everyQueryHasANonBlankDescriptionFromItsFirstCommentLine() throws IOException {
        for (AthenaQueries.Query q : AthenaQueries.load()) {
            assertFalse(q.description().isBlank(), q.name() + " needs a description");
            assertFalse(q.description().startsWith("--"), q.name() + ": the -- prefix must be stripped");
            String firstComment = Files.readAllLines(ATHENA_FOLDER.resolve(q.name() + ".sql")).stream()
                    .map(String::strip)
                    .filter(l -> l.startsWith("--"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError(q.name() + " has no -- comment line"));
            assertEquals(
                    firstComment.replaceFirst("^--\\s?", "").strip(),
                    q.description().strip(),
                    q.name());
        }
    }

    @Test
    void everyQuerySqlIsTheFileContent() throws IOException {
        for (AthenaQueries.Query q : AthenaQueries.load()) {
            String content = Files.readString(ATHENA_FOLDER.resolve(q.name() + ".sql"));
            assertEquals(content.strip(), q.sql().strip(), q.name());
        }
    }

    @Test
    void everyQueryFitsTheNamedQueryLimits() {
        // AWS::Athena::NamedQuery: Name 1-128, Description 1-1024, QueryString 1-262144 characters.
        for (AthenaQueries.Query q : AthenaQueries.load()) {
            assertTrue(q.name().length() <= 128, q.name() + ": name too long");
            assertTrue(q.description().length() <= 1024, q.name() + ": description too long");
            assertTrue(q.sql().length() <= 262_144, q.name() + ": query too long");
        }
    }

    @Test
    void everyQueryIsASingleStatement() {
        // A saved query runs as one statement in the console: a second statement after a ';' would fail.
        for (AthenaQueries.Query q : AthenaQueries.load()) {
            String body = SqlText.withoutComments(q.sql()).strip();
            if (body.endsWith(";")) {
                body = body.substring(0, body.length() - 1);
            }
            assertFalse(body.contains(";"), q.name() + " must hold one statement only");
        }
    }

    // ---------------------------------------------------------------- loader rules on a temp folder

    @Test
    void loadFromFolderUsesFileNameWithoutExtensionFirstCommentAndContent(@TempDir Path dir) throws IOException {
        String sql = "-- Average demand of one day\n-- second comment line\nSELECT 1\n";
        Files.writeString(dir.resolve("one_day.sql"), sql);

        List<AthenaQueries.Query> queries = AthenaQueries.load(dir);

        assertEquals(1, queries.size());
        AthenaQueries.Query q = queries.get(0);
        assertEquals("one_day", q.name());
        assertEquals("Average demand of one day", q.description());
        assertEquals(sql.strip(), q.sql().strip());
    }

    @Test
    void loadFromFolderSortsByName(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("b_query.sql"), "-- B\nSELECT 2\n");
        Files.writeString(dir.resolve("a_query.sql"), "-- A\nSELECT 1\n");
        Files.writeString(dir.resolve("c_query.sql"), "-- C\nSELECT 3\n");

        assertEquals(
                List.of("a_query", "b_query", "c_query"),
                AthenaQueries.load(dir).stream().map(AthenaQueries.Query::name).toList());
    }

    @Test
    void addedFileIsLoadedWithoutCodeChanges(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("first.sql"), "-- First\nSELECT 1\n");
        assertEquals(Set.of("first"), names(AthenaQueries.load(dir)));

        Files.writeString(dir.resolve("second.sql"), "-- Second\nSELECT 2\n");
        assertEquals(Set.of("first", "second"), names(AthenaQueries.load(dir)));
    }

    @Test
    void renamedOrRemovedFileIsFollowedWithoutCodeChanges(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("old_name.sql"), "-- Old\nSELECT 1\n");
        Files.writeString(dir.resolve("gone.sql"), "-- Gone\nSELECT 2\n");

        Files.move(dir.resolve("old_name.sql"), dir.resolve("new_name.sql"));
        Files.delete(dir.resolve("gone.sql"));

        assertEquals(Set.of("new_name"), names(AthenaQueries.load(dir)));
    }

    @Test
    void emptySqlFileFailsTheLoad(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("good.sql"), "-- Good\nSELECT 1\n");
        Files.writeString(dir.resolve("empty.sql"), "");

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> AthenaQueries.load(dir));
        assertTrue(String.valueOf(e.getMessage()).contains("empty"), "the error should name the file: " + e);
    }

    @Test
    void blankSqlFileFailsTheLoadLikeAnEmptyOne(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("blank.sql"), "  \n\n\t\n");

        assertThrows(IllegalStateException.class, () -> AthenaQueries.load(dir));
    }

    @Test
    void hiddenFilesAreSkipped(@TempDir Path dir) throws IOException {
        // Finder writes .DS_Store into any folder it opens; a hidden file is never a query (decided in #13).
        Files.writeString(dir.resolve("good.sql"), "-- Good\nSELECT 1\n");
        Files.writeString(dir.resolve(".DS_Store"), "binary junk");
        Files.writeString(dir.resolve(".hidden.sql"), "");

        List<AthenaQueries.Query> queries = AthenaQueries.load(dir);

        assertEquals(
                List.of("good"), queries.stream().map(AthenaQueries.Query::name).toList());
    }

    @Test
    void nonSqlFileFailsTheLoad(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("good.sql"), "-- Good\nSELECT 1\n");
        Files.writeString(dir.resolve("notes.txt"), "not a query");

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> AthenaQueries.load(dir));
        assertTrue(String.valueOf(e.getMessage()).contains("notes.txt"), "the error should name the file: " + e);
    }

    @Test
    void sqlFileWithoutACommentLineFailsTheLoad(@TempDir Path dir) throws IOException {
        // The description comes from the first -- line; a saved query without one would be unexplained in the console.
        Files.writeString(dir.resolve("no_description.sql"), "SELECT 1\n");

        assertThrows(IllegalStateException.class, () -> AthenaQueries.load(dir));
    }

    @Test
    void fileWithADoubleExtensionIsNotASqlFile(@TempDir Path dir) throws IOException {
        // "query.sql.bak" is a leftover copy: it must fail, not be silently skipped or saved as "query.sql".
        Files.writeString(dir.resolve("query.sql.bak"), "-- Copy\nSELECT 1\n");

        assertThrows(IllegalStateException.class, () -> AthenaQueries.load(dir));
    }

    private static Set<String> diff(Set<String> wanted, Set<String> got) {
        TreeSet<String> missing = new TreeSet<>(wanted);
        missing.removeAll(got);
        return missing;
    }
}
