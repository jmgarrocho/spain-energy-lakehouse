package dev.spainenergy.sparkjobs;

import dev.spainenergy.domain.SpanishDay;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Arguments of a daily job that reads bronze: {@code --date YYYY-MM-DD --bronze-root <uri> --catalog hadoop|glue
 * --warehouse <uri>}. Jobs that read only Iceberg tables reuse {@link #pairs} with their own keys.
 */
public record JobArgs(SpanishDay day, String bronzeRoot, CatalogType catalog, String warehouse) {

    private static final Set<String> KEYS = Set.of("--date", "--bronze-root", "--catalog", "--warehouse");

    public JobArgs {
        Objects.requireNonNull(day, "day");
        Objects.requireNonNull(bronzeRoot, "bronzeRoot");
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(warehouse, "warehouse");
    }

    /** @throws IllegalArgumentException on a missing, repeated, unknown or malformed argument */
    public static JobArgs parse(String[] args) {
        Map<String, String> values = pairs(args, KEYS);
        return new JobArgs(
                SpanishDay.parse(values.get("--date")),
                required(values, "--bronze-root"),
                CatalogType.parse(values.get("--catalog")),
                required(values, "--warehouse"));
    }

    /**
     * Reads {@code --name value} pairs, accepting only {@code keys}.
     *
     * @throws IllegalArgumentException on an odd count, an unknown key or a repeated key
     */
    static Map<String, String> pairs(String[] args, Set<String> keys) {
        if (args == null) {
            throw new IllegalArgumentException("Arguments are required");
        }
        if (args.length % 2 != 0) {
            throw new IllegalArgumentException("Arguments must be --name value pairs");
        }
        Map<String, String> values = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) {
            String key = args[i];
            if (!keys.contains(key)) {
                throw new IllegalArgumentException("Unknown argument '" + key + "', expected one of " + keys);
            }
            if (values.put(key, args[i + 1]) != null) {
                throw new IllegalArgumentException("Argument " + key + " given twice");
            }
        }
        return values;
    }

    /** @throws IllegalArgumentException if the value is missing or blank */
    static String required(Map<String, String> values, String key) {
        String value = values.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Argument " + key + " is required");
        }
        return value;
    }
}
