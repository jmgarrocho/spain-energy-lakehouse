package dev.spainenergy.infra;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import software.amazon.awscdk.services.athena.CfnNamedQuery;
import software.amazon.awscdk.services.athena.CfnWorkGroup;
import software.constructs.Construct;

/**
 * The Athena example queries (#13): one saved query ({@code AWS::Athena::NamedQuery}) per {@code .sql} file in the
 * {@code athena/} resource folder, in the {@code lakehouse} workgroup and the {@code gold} database. Adding, renaming
 * or removing a file changes the saved queries with no code change. Saved queries are free; every change replaces
 * the resource.
 * https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/aws-resource-athena-namedquery.html
 */
final class AthenaQueries {

    static final String RESOURCE_FOLDER = "athena";
    static final String DATABASE = "gold";
    private static final String SQL_SUFFIX = ".sql";
    private static final String COMMENT = "--";

    /** Limits of AWS::Athena::NamedQuery: Name 1-128, Description 1-1024, QueryString 1-262144 characters. */
    private static final int MAX_NAME = 128;

    private static final int MAX_DESCRIPTION = 1024;
    private static final int MAX_QUERY = 262_144;

    /**
     * One saved query.
     *
     * @param name the file name without {@code .sql}
     * @param description the file's first line, a {@code --} comment, without the {@code --}
     * @param sql the whole file, comments included
     */
    record Query(String name, String description, String sql) {}

    private AthenaQueries() {}

    /**
     * The queries in the {@code athena/} classpath folder, sorted by name. The CDK app runs from {@code
     * target/classes} ({@code cdk.json}: {@code mvn compile exec:java}), so the folder is a directory; reading it from
     * a jar is not supported (decided in #13).
     */
    static List<Query> load() {
        URL url = AthenaQueries.class.getClassLoader().getResource(RESOURCE_FOLDER);
        if (url == null) {
            throw new IllegalStateException("resource folder not found on the classpath: " + RESOURCE_FOLDER);
        }
        URI uri;
        try {
            uri = url.toURI();
        } catch (URISyntaxException e) {
            throw new IllegalStateException("bad resource URL: " + url, e);
        }
        if (!"file".equals(uri.getScheme())) {
            throw new IllegalStateException("the Athena queries must be read from a directory (run the CDK app from"
                    + " target/classes), not from: " + uri);
        }
        return load(Path.of(uri));
    }

    /**
     * The queries in {@code folder}, sorted by name.
     *
     * Hidden files (name starting with {@code .}) are skipped.
     *
     * @throws IllegalStateException if the folder has no query, a file that is not {@code .sql}, an empty query, or
     *     a query whose first line is not a {@code --} description
     */
    static List<Query> load(Path folder) {
        List<Path> files;
        try (Stream<Path> listing = Files.list(folder)) {
            // Hidden files (.DS_Store from Finder, editor swap files) are never queries (decided in #13).
            files = listing.filter(p -> !p.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list " + folder, e);
        }
        List<Query> queries = new ArrayList<>();
        for (Path file : files) {
            queries.add(read(file));
        }
        if (queries.isEmpty()) {
            throw new IllegalStateException("no Athena query in " + folder);
        }
        return List.copyOf(queries);
    }

    private static Query read(Path file) {
        String fileName = file.getFileName().toString();
        if (Files.isDirectory(file) || !fileName.endsWith(SQL_SUFFIX)) {
            throw new IllegalStateException("only .sql files belong in the Athena query folder: " + file);
        }
        String name = fileName.substring(0, fileName.length() - SQL_SUFFIX.length());
        String sql;
        try {
            sql = Files.readString(file, StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        }
        if (sql.isEmpty()) {
            throw new IllegalStateException("empty Athena query: " + file);
        }
        String firstLine = sql.lines().findFirst().orElseThrow().strip();
        if (!firstLine.startsWith(COMMENT)) {
            throw new IllegalStateException("the first line of " + file + " must be a -- description");
        }
        String description = firstLine.substring(COMMENT.length()).strip();
        if (description.isEmpty()) {
            throw new IllegalStateException("empty description in " + file);
        }
        if (name.isEmpty() || name.length() > MAX_NAME) {
            throw new IllegalStateException("query name must be 1-" + MAX_NAME + " characters: " + file);
        }
        if (description.length() > MAX_DESCRIPTION || sql.length() > MAX_QUERY) {
            throw new IllegalStateException("description or query over the NamedQuery limits: " + file);
        }
        return new Query(name, description, sql);
    }

    /** One {@code CfnNamedQuery} per query, created after the workgroup (it references it by {@code Ref}). */
    static List<CfnNamedQuery> create(Construct scope, CfnWorkGroup workGroup, List<Query> queries) {
        return queries.stream()
                .map(q -> CfnNamedQuery.Builder.create(scope, "AthenaQuery-" + q.name())
                        .name(q.name())
                        .description(q.description())
                        .database(DATABASE)
                        .workGroup(workGroup.getRef())
                        .queryString(q.sql())
                        .build())
                .toList();
    }
}
