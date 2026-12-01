package dev.spainenergy.insights.adapters.out.trino;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Hand-written JDBC fake built with {@link Proxy}: one {@link Connection} whose {@link Statement} or
 * {@link PreparedStatement} serves the configured rows (six columns, all strings, {@code null} = SQL NULL) as a
 * {@link ResultSet}. It records the SQL and whether each object was closed. The result set only supports
 * {@code getString} (by index or label), because the gold contract reads every column as a string so a NULL is
 * visible as {@code null}. Bind parameters are rejected: the SQL must be the shared gold query as is. No network.
 */
public final class FakeJdbc {

    public static final List<String> COLUMNS = List.of(
            "hour_start_utc", "series_code", "avg_demand_mw", "min_demand_mw", "max_demand_mw", "interval_count");

    /** Harmless tuning calls a reader may make on a connection or statement. */
    private static final Set<String> ALLOWED_SETTERS = Set.of(
            "setQueryTimeout",
            "setFetchSize",
            "setFetchDirection",
            "setMaxRows",
            "setReadOnly",
            "setAutoCommit",
            "setSchema",
            "setCatalog",
            "setNetworkTimeout",
            "clearWarnings");

    private final List<String[]> rows = new ArrayList<>();
    private final List<String> executedSql = new ArrayList<>();
    private SQLException queryFailure;
    private int connectionsOpened;
    private boolean connectionClosed;
    private boolean statementCreated;
    private boolean statementClosed;
    private int queryTimeoutSeconds;
    private boolean resultSetCreated;
    private boolean resultSetClosed;

    /** One data row: the six gold columns in order. */
    public FakeJdbc withRow(String... values) {
        rows.add(values.clone());
        return this;
    }

    public FakeJdbc withRows(List<String[]> data) {
        data.forEach(r -> rows.add(r.clone()));
        return this;
    }

    /** {@code executeQuery} throws this, as a driver does for a failed query. */
    public FakeJdbc failingWith(SQLException failure) {
        this.queryFailure = failure;
        return this;
    }

    /** The {@code Supplier<Connection>} the reader is given. */
    public Connection connection() {
        connectionsOpened++;
        return proxy(Connection.class, (p, m, args) -> switch (m.getName()) {
            case "createStatement" -> {
                if (args != null && args.length > 0) {
                    throw new UnsupportedOperationException("FakeJdbc: createStatement with options");
                }
                yield statement(Statement.class, null);
            }
            case "prepareStatement" -> {
                if (args.length != 1) {
                    throw new UnsupportedOperationException("FakeJdbc: prepareStatement with options");
                }
                yield statement(PreparedStatement.class, (String) args[0]);
            }
            case "close" -> {
                connectionClosed = true;
                yield null;
            }
            case "isClosed" -> connectionClosed;
            case "getWarnings" -> null;
            default -> common(p, m.getName(), args, "Connection");
        });
    }

    private <T extends Statement> T statement(Class<T> type, String preparedSql) {
        statementCreated = true;
        return proxy(type, (p, m, args) -> switch (m.getName()) {
            case "executeQuery" -> {
                String sql = preparedSql != null ? preparedSql : (String) args[0];
                if (preparedSql != null && args != null && args.length > 0) {
                    throw new UnsupportedOperationException("FakeJdbc: executeQuery(String) on a PreparedStatement");
                }
                executedSql.add(sql);
                if (queryFailure != null) {
                    throw queryFailure;
                }
                yield resultSet();
            }
            case "close" -> {
                statementClosed = true;
                yield null;
            }
            case "setQueryTimeout" -> {
                queryTimeoutSeconds = (Integer) args[0];
                yield null;
            }
            case "isClosed" -> statementClosed;
            case "getWarnings" -> null;
            default -> common(p, m.getName(), args, type.getSimpleName());
        });
    }

    private ResultSet resultSet() {
        resultSetCreated = true;
        int[] cursor = {-1};
        boolean[] lastNull = {false};
        return proxy(ResultSet.class, (p, m, args) -> switch (m.getName()) {
            case "next" -> {
                cursor[0]++;
                yield cursor[0] < rows.size();
            }
            case "getString" -> {
                if (cursor[0] < 0 || cursor[0] >= rows.size()) {
                    throw new SQLException("FakeJdbc: no current row");
                }
                int index = args[0] instanceof Integer i ? i : COLUMNS.indexOf((String) args[0]) + 1;
                if (index < 1 || index > COLUMNS.size()) {
                    throw new SQLException("FakeJdbc: no column " + args[0]);
                }
                String[] row = rows.get(cursor[0]);
                String value = index <= row.length ? row[index - 1] : null;
                lastNull[0] = value == null;
                yield value;
            }
            case "wasNull" -> lastNull[0];
            case "findColumn" -> {
                int index = COLUMNS.indexOf((String) args[0]);
                if (index < 0) {
                    throw new SQLException("FakeJdbc: no column " + args[0]);
                }
                yield index + 1;
            }
            case "close" -> {
                resultSetClosed = true;
                yield null;
            }
            case "isClosed" -> resultSetClosed;
            case "getWarnings" -> null;
            default -> {
                if (m.getName().startsWith("get")) {
                    throw new UnsupportedOperationException(
                            "FakeJdbc ResultSet." + m.getName() + ": read every column with getString");
                }
                yield common(p, m.getName(), args, "ResultSet");
            }
        });
    }

    private static Object common(Object proxy, String name, Object[] args, String type) {
        switch (name) {
            case "toString":
                return "FakeJdbc." + type;
            case "hashCode":
                return System.identityHashCode(proxy);
            case "equals":
                return proxy == args[0];
            default:
                if (ALLOWED_SETTERS.contains(name)) {
                    return null;
                }
                throw new UnsupportedOperationException(
                        "FakeJdbc " + type + "." + name + (args == null ? "()" : Arrays.toString(args)));
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(FakeJdbc.class.getClassLoader(), new Class<?>[] {type}, handler);
    }

    public List<String> executedSql() {
        return List.copyOf(executedSql);
    }

    public int connectionsOpened() {
        return connectionsOpened;
    }

    public boolean connectionClosed() {
        return connectionClosed;
    }

    public boolean statementCreated() {
        return statementCreated;
    }

    /** Seconds passed to {@code Statement.setQueryTimeout}, 0 when never called (JDBC's "no limit"). */
    public int queryTimeoutSeconds() {
        return queryTimeoutSeconds;
    }

    public boolean statementClosed() {
        return statementClosed;
    }

    public boolean resultSetCreated() {
        return resultSetCreated;
    }

    public boolean resultSetClosed() {
        return resultSetClosed;
    }
}
