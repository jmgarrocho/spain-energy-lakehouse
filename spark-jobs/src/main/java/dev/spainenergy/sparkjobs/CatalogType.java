package dev.spainenergy.sparkjobs;

import java.util.Locale;

/** Where the Iceberg tables are registered: a directory on disk (local runs, tests) or the Glue Data Catalog. */
public enum CatalogType {
    HADOOP,
    GLUE;

    public static CatalogType parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("Catalog is required, expected hadoop or glue");
        }
        try {
            return valueOf(text.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid catalog '" + text + "', expected hadoop or glue", e);
        }
    }
}
