package dev.spainenergy.sparkjobs;

import dev.spainenergy.domain.SpanishDay;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Arguments of a daily job: {@code --date YYYY-MM-DD --bronze-root <uri> --catalog hadoop|glue --warehouse <uri>}. */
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
        if (args == null) {
            throw new IllegalArgumentException("Arguments are required");
        }
        if (args.length % 2 != 0) {
            throw new IllegalArgumentException("Arguments must be --name value pairs");
        }
        Map<String, String> values = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) {
            String key = args[i];
            if (!KEYS.contains(key)) {
                throw new IllegalArgumentException("Unknown argument '" + key + "', expected one of " + KEYS);
            }
            if (values.put(key, args[i + 1]) != null) {
                throw new IllegalArgumentException("Argument " + key + " given twice");
            }
        }
        return new JobArgs(
                SpanishDay.parse(values.get("--date")),
                required(values, "--bronze-root"),
                CatalogType.parse(values.get("--catalog")),
                required(values, "--warehouse"));
    }

    private static String required(Map<String, String> values, String key) {
        String value = values.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Argument " + key + " is required");
        }
        return value;
    }
}
