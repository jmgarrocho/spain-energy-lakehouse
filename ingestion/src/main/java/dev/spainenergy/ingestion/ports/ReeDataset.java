package dev.spainenergy.ingestion.ports;

/**
 * REE REData datasets ingested into bronze. Add a value to ingest one more. Each dataset can take up to 40 s and
 * they run one after another: check the Lambda timeout ({@code LakehouseStack.INGESTION_TIMEOUT}, 120 s).
 */
public enum ReeDataset {
    /** National demand: real, scheduled and forecast, in 5-minute steps. */
    DEMAND_REAL_TIME("demanda/demanda-tiempo-real", "demand-real-time");

    private final String path;
    private final String slug;

    ReeDataset(String path, String slug) {
        this.path = path;
        this.slug = slug;
    }

    /** Path under {@code /datos/} in the REE API. */
    public String path() {
        return path;
    }

    /** Name used in the bronze key. */
    public String slug() {
        return slug;
    }
}
