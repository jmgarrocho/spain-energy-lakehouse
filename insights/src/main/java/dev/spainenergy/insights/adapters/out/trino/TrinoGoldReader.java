package dev.spainenergy.insights.adapters.out.trino;

import dev.spainenergy.domain.SpanishDay;
import dev.spainenergy.insights.adapters.out.GoldQuery;
import dev.spainenergy.insights.adapters.out.GoldRows;
import dev.spainenergy.insights.ports.DemandSeries;
import dev.spainenergy.insights.ports.GoldDemandReader;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Reads a day of gold through Trino over JDBC, for the local demo (#42), where Floci's Athena (DuckDB) lacks
 * {@code to_iso8601}. Runs {@link GoldQuery}, the same SQL as the Athena reader, and parses the cells with the same
 * rules ({@link GoldRows}). Every cell is read with {@code getString}, so a SQL NULL is seen as null in any column.
 * The query is bounded by {@link #QUERY_TIMEOUT_SECONDS} (Trino's own default limit is far longer); the connection,
 * statement and result set are always closed.
 */
public final class TrinoGoldReader implements GoldDemandReader {

    /**
     * A one-partition read takes about a second on the demo's Trino. With the 150 s Ollama timeout this keeps one
     * invocation below the 3 min Lambda timeout, so a stuck query fails with a clear error (decided in #42 review).
     */
    static final int QUERY_TIMEOUT_SECONDS = 20;

    private final Supplier<Connection> connections;

    /** @param connections opens a new connection per read, e.g. {@code DriverManager.getConnection(url, user, null)} */
    public TrinoGoldReader(Supplier<Connection> connections) {
        this.connections = Objects.requireNonNull(connections, "connections");
    }

    @Override
    public DemandSeries read(SpanishDay day) {
        GoldRows rows = new GoldRows("Trino");
        try (Connection connection = connections.get();
                Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet result = statement.executeQuery(GoldQuery.sql(day))) {
                while (result.next()) {
                    List<String> cells = new ArrayList<>(GoldQuery.COLUMNS);
                    for (int i = 1; i <= GoldQuery.COLUMNS; i++) {
                        cells.add(result.getString(i));
                    }
                    rows.add(cells);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Trino query for " + day.date() + " failed: " + e.getMessage(), e);
        }
        return rows.series(day);
    }
}
