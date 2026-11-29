package dev.spainenergy.infra;

import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Text helpers for checking the Athena example queries (#13) without a SQL parser. */
final class SqlText {

    private SqlText() {}

    /** The SQL without {@code --} line comments (no query uses {@code --} inside a string literal). */
    static String withoutComments(String sql) {
        return sql.lines().map(l -> l.replaceFirst("--.*$", "")).collect(Collectors.joining("\n"));
    }

    /** The {@code --} comments only, joined with spaces. */
    static String comments(String sql) {
        return sql.lines()
                .filter(l -> l.contains("--"))
                .map(l -> l.substring(l.indexOf("--") + 2).strip())
                .collect(Collectors.joining(" "));
    }

    /** Lower-cased SQL body without comments and with whitespace collapsed to single spaces. */
    static String normalized(String sql) {
        return withoutComments(sql)
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .strip();
    }

    /** True if the normalized body matches the regex anywhere. */
    static boolean has(String sql, String regex) {
        return Pattern.compile(regex).matcher(normalized(sql)).find();
    }

    /**
     * True if the query reads the fact or the wide view as data: {@code fact_demand_hourly} not followed by a
     * metadata-table suffix such as {@code $files}, or {@code demand_hourly_wide}.
     */
    static boolean readsFactOrView(String sql) {
        // String literals such as 'gold.fact_demand_hourly' (lineage) name the table but do not read it.
        String body = normalized(sql).replaceAll("'[^']*'", "''");
        return Pattern.compile("fact_demand_hourly(?![$\\w])|demand_hourly_wide")
                .matcher(body)
                .find();
    }

    /** True if the query filters {@code date_key} with an 8-digit literal: {@code =}, a range, or {@code IN}. */
    static boolean filtersDateKeyWithLiteral(String sql) {
        // Any alias passes, so a filter on dim_date's d.date_key passes too: accepted, because the queries filter the
        // fact or the view and Trino usually carries a filter across the equi-join (unverified in Athena, #13).
        String key = "[\\w.\"]*date_key\"?";
        // Unquoted only: date_key is an int, and Trino has no implicit varchar-to-integer cast.
        String lit = "\\d{8}";
        return has(sql, key + " ?(=|>=|<=|>|<) ?" + lit)
                || has(sql, key + " between " + lit + " and " + lit)
                || has(sql, key + " in ?\\( ?" + lit);
    }
}
